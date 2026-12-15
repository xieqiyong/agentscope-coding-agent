package com.agentplatform.runtime.agentscope;

import com.agentplatform.common.exception.BusinessException;
import com.agentplatform.persistence.entity.ConversationMessageEntity;
import com.agentplatform.persistence.repository.PatchFileRepository;
import com.agentplatform.persistence.repository.PatchRepository;
import com.agentplatform.runtime.model.AgentRunResult;
import com.agentplatform.runtime.model.RuntimeContext;
import com.agentplatform.runtime.model.RuntimeEvent;
import com.agentplatform.runtime.model.RuntimeEventSink;
import com.agentplatform.runtime.model.RuntimeEventType;
import com.agentplatform.runtime.service.ToolApprovalService;
import com.agentplatform.runtime.tool.CodingAgentCommandTools;
import com.agentplatform.runtime.tool.CodingAgentWebSearchTools;
import com.agentplatform.runtime.tool.CodingAgentWorkspaceTools;
import com.agentplatform.sandbox.CommandSandboxService;
import com.agentplatform.sandbox.PatchApplyService;
import com.agentplatform.sandbox.SandboxPathResolver;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolSuspendException;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * AgentScope 运行时适配器。
 * 这个类只负责把平台上下文转换成 AgentScope 调用，平台自己的沙箱、记忆、审计仍然由外层模块控制。
 */
@Component
public class AgentScopeRuntimeAdapter {

    private static final Logger log = LoggerFactory.getLogger(AgentScopeRuntimeAdapter.class);

    /**
     * 框架主状态（AgentState）在状态存储里的组件标识，与 ReActAgent 内部使用的字面量保持一致。
     */
    private static final String AGENT_STATE_COMPONENT_ID = "agent_state";

    /**
     * 上下文压缩触发阈值（估算 token），对应内置压缩的 triggerTokens。
     * 中文注释：必须大于框架的保留预算（默认上限 8000），压缩后上下文回落到保留量加摘要，再次越界才重触发。
     */
    @org.springframework.beans.factory.annotation.Value("${agent.runtime.context-compression.threshold-tokens:16000}")
    private int compressionThresholdTokens;

    /**
     * 压缩工作区根目录：框架的索引与逐出文件存放在此目录下（按工作区 ID 分子目录），不写入用户项目目录。
     */
    @org.springframework.beans.factory.annotation.Value("${agent.runtime.context-compression.data-dir:data/compaction}")
    private String compressionDataDir;


    @Resource
    private SandboxPathResolver sandboxPathResolver;

    @Resource
    private PatchRepository patchRepository;

    @Resource
    private PatchFileRepository patchFileRepository;

    @Resource
    private PatchApplyService patchApplyService;

    @Resource
    private CommandSandboxService commandSandboxService;

    @Resource
    private AgentScopeSessionManager sessionManager;

    @Resource
    private AgentScopePermissionContextFactory permissionContextFactory;

    @Resource
    private AgentScopeHarnessProperties harnessProperties;

    public AgentRunResult execute(RuntimeContext context, RuntimeEventSink sink) {
        validateModel(context);
        long startedNanos = System.nanoTime();

        emitSessionBindingStarted(context, sink);
        AgentScopeSessionBinding sessionBinding = sessionManager.bind(context);
        emitSessionLoaded(context, sink, sessionBinding, elapsedMs(startedNanos));

        AgentScopeTraceRecorder recorder = new AgentScopeTraceRecorder(context, sink);
        try {
            List<Msg> inputMessages = buildInputMessages(context, sessionBinding);
            // 按开关在 harness 底座与原 ReActAgent 之间分流。两者 streamEvents 都返回 core.event.AgentEvent，
            // 复用同一个 recorder 做旁路观察和翻译。
            if (harnessProperties.isEnabled()) {
                runHarness(context, sessionBinding, recorder, inputMessages);
            } else {
                runReact(context, sessionBinding, recorder, inputMessages);
            }
            return buildResult(context, recorder, inputText(context));
        } catch (Exception e) {
            if (isBlockingTimeout(e)) {
                throw new RuntimeException("AgentScope 执行超时，当前运行超时 " + context.getTimeoutSeconds() + " 秒", e);
            }
            throw new RuntimeException("AgentScope 执行失败: " + e.getMessage(), e);
        }
    }

    /**
     * 原路径：用 ReActAgent + 手写工作区工具执行。
     */
    private void runReact(RuntimeContext context, AgentScopeSessionBinding sessionBinding,
                          AgentScopeTraceRecorder recorder, List<Msg> inputMessages) throws Exception {
        try (WorkspaceManager compactionWorkspace = openCompactionWorkspace(context);
             ReActAgent agent = buildAgent(context, sessionBinding, compactionWorkspace)) {
            agent.streamEvents(inputMessages, agentScopeRuntimeContext(sessionBinding))
                    .doOnNext(recorder::record)
                    .collectList()
                    .block(Duration.ofSeconds(context.getTimeoutSeconds()));
        }
    }

    /**
     * harness 路径：用 HarnessAgent + 自带 FilesystemTool 执行。
     */
    private void runHarness(RuntimeContext context, AgentScopeSessionBinding sessionBinding,
                            AgentScopeTraceRecorder recorder, List<Msg> inputMessages) throws Exception {
        try (HarnessAgent agent = buildHarnessAgent(context, sessionBinding)) {
            // 与 ReAct 路径使用同一套 RuntimeContext，保证两条路径读写同一个状态键
            agent.streamEvents(inputMessages, agentScopeRuntimeContext(sessionBinding))
                    .doOnNext(recorder::record)
                    .collectList()
                    .block(Duration.ofSeconds(context.getTimeoutSeconds()));
        }
    }

    public AgentRunResult executeDirectAnswer(RuntimeContext context, RuntimeEventSink sink) {
        validateModel(context);
        AgentScopeTraceRecorder recorder = new AgentScopeTraceRecorder(context, sink);
        try (ReActAgent agent = buildDirectAnswerAgent(context)) {
            List<Msg> inputMessages = buildDirectAnswerMessages(context);
            agent.streamEvents(inputMessages)
                    .doOnNext(recorder::record)
                    .collectList()
                    .block(Duration.ofSeconds(directAnswerTimeoutSeconds(context)));

            return buildResult(context, recorder, directAnswerInputText(context));
        } catch (Exception e) {
            if (isBlockingTimeout(e)) {
                throw new RuntimeException("DirectAnswerAgent 执行超时，当前运行超时 "
                        + directAnswerTimeoutSeconds(context) + " 秒", e);
            }
            throw new RuntimeException("DirectAnswerAgent 执行失败: " + e.getMessage(), e);
        }
    }

    public AgentRunResult resumeAfterApproval(RuntimeContext context,
                                              ToolApprovalService.ToolApprovalPayload payload,
                                              boolean approved,
                                              RuntimeEventSink sink) {
        validateModel(context);
        long startedNanos = System.nanoTime();

        emitSessionBindingStarted(context, sink);
        AgentScopeSessionBinding sessionBinding = sessionManager.bind(context);
        if (!sessionBinding.isEnabled()) {
            throw new BusinessException(409, "AgentScope Session 未启用，无法恢复等待审批的工具调用");
        }
        emitSessionLoaded(context, sink, sessionBinding, elapsedMs(startedNanos));

        try (WorkspaceManager compactionWorkspace = openCompactionWorkspace(context);
             ReActAgent agent = buildAgent(context, sessionBinding, compactionWorkspace)) {
            AgentScopeTraceRecorder recorder = new AgentScopeTraceRecorder(context, sink);
            List<Msg> inputMessages = buildConfirmMessages(payload, approved);
            agent.streamEvents(inputMessages, agentScopeRuntimeContext(sessionBinding))
                    .doOnNext(recorder::record)
                    .collectList()
                    .block(Duration.ofSeconds(context.getTimeoutSeconds()));

            return buildResult(context, recorder, "CONFIRM_RESULT: " + approved);
        } catch (Exception e) {
            if (isBlockingTimeout(e)) {
                throw new RuntimeException("AgentScope 审批恢复超时，当前运行超时 "
                        + context.getTimeoutSeconds() + " 秒", e);
            }
            throw new RuntimeException("AgentScope 审批恢复失败: " + e.getMessage(), e);
        }
    }

    /**
     * 构建传给 AgentScope 的运行上下文。
     * 中文注释：框架用 ctx.userId 与 ctx.sessionId 定位状态存储里的键（state:&lt;userId&gt;:&lt;sessionId&gt;）。
     * 之前调用的是不带上下文的 streamEvents，框架落到默认 userId "unknown"，而会话管理器检查的是
     * "coding-agent" 下的键，两者永远对不上：平台每轮都判定状态不存在、把数据库历史整段重新喂入，
     * 而框架其实又从 "unknown" 键恢复了上一轮的状态，于是历史被重复叠加、逐轮膨胀，压缩结果也读不回来。
     */
    private io.agentscope.core.agent.RuntimeContext agentScopeRuntimeContext(AgentScopeSessionBinding sessionBinding) {
        io.agentscope.core.agent.RuntimeContext.Builder builder =
                io.agentscope.core.agent.RuntimeContext.builder()
                        .userId(AgentScopeSessionManager.storeUserId());
        if (sessionBinding.isEnabled()) {
            builder.sessionId(sessionBinding.getSessionId());
        }
        return builder.build();
    }

    /**
     * 打开压缩专用的工作区管理器。
     * 中文注释：内置压缩需要一个 WorkspaceManager 来存放索引与逐出的大结果；这里固定指向平台 data 目录，
     * 绝不指向用户项目根目录，避免框架向用户代码仓库写入文件。
     */
    private WorkspaceManager openCompactionWorkspace(RuntimeContext context) {
        try {
            Path projectRoot = Path.of(context.getWorkspace().getRootPath()).toAbsolutePath().normalize();
            Path root = Path.of(compressionDataDir).toAbsolutePath().normalize()
                    .resolve(String.valueOf(context.getWorkspace().getId()));
            if (root.equals(projectRoot) || root.startsWith(projectRoot)) {
                // 防御：压缩目录一旦落到用户项目内就拒绝启动，守住工作区边界
                throw new IllegalStateException("上下文压缩目录不能位于用户项目目录内：" + root);
            }
            Files.createDirectories(root);
            return new WorkspaceManager(root);
        } catch (java.io.IOException e) {
            throw new RuntimeException("初始化上下文压缩目录失败: " + e.getMessage(), e);
        }
    }

    private ReActAgent buildAgent(RuntimeContext context, AgentScopeSessionBinding sessionBinding,
                                  WorkspaceManager compactionWorkspace) {
        PermissionContextState permissionContext = permissionContextFactory.build();
        ReActAgent.Builder agentBuilder = ReActAgent.builder()
                .name("coding-agent")
                .description("带工作区沙箱工具的编码智能体")
                .sysPrompt(context.getSystemPrompt())
                .model(buildModel(context))
                .toolkit(buildToolkit(context))
                .permissionContext(permissionContext)
                .maxIters(context.getMaxIterations())
                // 上下文压缩：使用 AgentScope 内置的 CompactionMiddleware。每个推理步前检查，超过阈值时
                // 把较早历史摘要化并写回 AgentState（跨步、跨轮次持续生效），之后再次越界会再次触发。
                // 配置约束：triggerTokens 必须大于保留预算 keepTokens（框架默认按预算推导，上限 8000），
                // 否则压缩后的上下文仍高于触发线，会每个推理步都重新摘要。触发线与保留量之间形成回差。
                // 关闭 flushBeforeCompact：harness 的长期记忆刷写会额外调一次模型，平台已有自己的记忆系统。
                .middleware(new CompactionMiddleware(
                        compactionWorkspace,
                        buildModel(context),
                        CompactionConfig.builder()
                                .triggerTokens(compressionThresholdTokens)
                                .flushBeforeCompact(false)
                                .build()));

        if (sessionBinding.isEnabled()) {
            agentBuilder.stateStore(sessionBinding.getStateStore())
                    .defaultSessionId(sessionBinding.getSessionId())
                    .enablePendingToolRecovery(true);
        }
        ReActAgent agent = agentBuilder.build();
        applyRuntimePermissionRules(agent, permissionContext);
        return agent;
    }

    /**
     * 构建 harness 底座 Agent（PoC）。
     * 用 harness 自带的 workspace + 本地只读文件系统 + FilesystemTool 替代手写工具，
     * 关闭 shell/memory/subagent/skill 等高级能力以收敛验证范围。model/stateStore/permission 复用现有逻辑。
     */
    private HarnessAgent buildHarnessAgent(RuntimeContext context, AgentScopeSessionBinding sessionBinding) {
        String rootPath = context.getWorkspace().getRootPath();
        LocalFilesystemSpec filesystemSpec = new LocalFilesystemSpec()
                .project(Path.of(rootPath))
                .projectWritable(false);

        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("coding-agent-harness")
                .description("基于 harness 底座的编码智能体")
                .sysPrompt(context.getSystemPrompt())
                .model(buildModel(context))
                .workspace(rootPath)
                .filesystem(filesystemSpec)
                .permissionContext(permissionContextFactory.build())
                .maxIters(context.getMaxIterations())
                .disableShellTool()
                .disableMemoryTools()
                .disableSubagents()
                .disableDynamicSkills()
                .disableDefaultWorkspaceSkills();

        if (sessionBinding.isEnabled()) {
            builder.stateStore(sessionBinding.getStateStore())
                    .defaultSessionId(sessionBinding.getSessionId())
                    .enablePendingToolRecovery(true);
        }
        return builder.build();
    }

    private ReActAgent buildDirectAnswerAgent(RuntimeContext context) {
        return ReActAgent.builder()
                .name(directAnswerAgentName(context))
                .description("当前智能体的轻量直接回答模式")
                .sysPrompt(buildDirectAnswerPrompt(context))
                .model(buildModel(context))
                .toolkit(new Toolkit())
                .maxIters(1)
                .build();
    }

    private void applyRuntimePermissionRules(ReActAgent agent, PermissionContextState permissionContext) {
        if (agent == null || permissionContext == null) {
            return;
        }
        for (List<PermissionRule> rules : permissionContext.getAskRules().values()) {
            for (PermissionRule rule : rules) {
                agent.getPermissionEngine().addRule(rule);
            }
        }
        for (List<PermissionRule> rules : permissionContext.getDenyRules().values()) {
            for (PermissionRule rule : rules) {
                agent.getPermissionEngine().addRule(rule);
            }
        }
        for (List<PermissionRule> rules : permissionContext.getAllowRules().values()) {
            for (PermissionRule rule : rules) {
                agent.getPermissionEngine().addRule(rule);
            }
        }
    }

    private Toolkit buildToolkit(RuntimeContext context) {
        Toolkit toolkit = new Toolkit();
        CodingAgentWorkspaceTools workspaceTools =
                new CodingAgentWorkspaceTools(context, sandboxPathResolver, patchRepository, patchFileRepository, patchApplyService);
        toolkit.registerTool(workspaceTools);
        toolkit.registerTool(new CodingAgentCommandTools(context, commandSandboxService));
        toolkit.registerTool(new CodingAgentWebSearchTools());
        return toolkit;
    }

    private OpenAIChatModel buildModel(RuntimeContext context) {
        String modelBaseUrl = normalizeModelBaseUrl(context.getModelBaseUrl());
        OpenAIChatModel.Builder modelBuilder = OpenAIChatModel.builder()
                .baseUrl(modelBaseUrl)
                .modelName(context.getModelName())
                .stream(true);
        if (StringUtils.hasText(context.getApiKey())) {
            modelBuilder.apiKey(context.getApiKey());
        }
        return modelBuilder.build();
    }

    private List<Msg> buildConfirmMessages(ToolApprovalService.ToolApprovalPayload payload, boolean approved) {
        ConfirmResult confirmResult = new ConfirmResult(approved, payload.toolCall());
        Msg message = UserMessage.builder()
                .textContent(approved ? "用户已批准上一次工具调用。" : "用户已拒绝上一次工具调用。")
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.of(confirmResult)))
                .build();
        return List.of(message);
    }

    private AgentRunResult buildResult(RuntimeContext context, AgentScopeTraceRecorder recorder, String inputText) {
        AgentRunResult result = new AgentRunResult();
        result.setRunId(context.getRunId());
        result.setConversationId(context.getConversationId());
        result.setTraceId(context.getTraceId());
        result.setAnswer(recorder.answer());
        result.setInputTokens(recorder.inputTokensOrEstimate(inputText));
        result.setOutputTokens(recorder.outputTokensOrEstimate(recorder.answer()));
        result.setCachedTokens(recorder.cachedTokens());
        result.setCostUsd(recorder.costUsd());
        result.setModelCallCount(recorder.getModelCallCount());
        result.setStatus("COMPLETED");
        return result;
    }

    private AgentRunResult buildInterruptedResult(RuntimeContext context,
                                                  AgentScopeTraceRecorder recorder,
                                                  String inputText) {
        AgentRunResult result = buildResult(context, recorder, inputText);
        result.setStatus("WAITING_APPROVAL");
        return result;
    }

    private boolean isBlockingTimeout(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.toLowerCase().contains("timeout")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean hasCause(Throwable throwable, Class<? extends Throwable> expectedType) {
        Throwable current = throwable;
        while (current != null) {
            if (expectedType.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private void validateModel(RuntimeContext context) {
        if (!StringUtils.hasText(context.getModelBaseUrl())) {
            throw new BusinessException(400, "模型地址 baseUrl 不能为空");
        }
        if (!StringUtils.hasText(context.getModelName())) {
            throw new BusinessException(400, "模型名称不能为空");
        }
    }

    private String normalizeModelBaseUrl(String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String chatCompletionsSuffix = "/chat/completions";
        if (normalized.endsWith(chatCompletionsSuffix)) {
            // AgentScope/OpenAI SDK 需要基础地址，不能传完整的 chat-completions 接口地址。
            normalized = normalized.substring(0, normalized.length() - chatCompletionsSuffix.length());
        }
        return normalized;
    }

    private List<Msg> buildInputMessages(RuntimeContext context, AgentScopeSessionBinding sessionBinding) {
        if (context.isAgentScopeSessionEnabled() && context.isAgentScopeStateExists()) {
            // 状态已存在：历史由框架从 AgentState 恢复，这里只补状态里看不到的直答轮次，再带上当前消息
            List<Msg> messages = quickAnswerMessagesSinceLastAgentTurn(context, sessionBinding);
            messages.add(new UserMessage(context.getCommand().getMessage()));
            return messages;
        }

        List<Msg> messages = new ArrayList<>();
        for (ConversationMessageEntity message : context.getRecentMessages()) {
            if (message == null || !StringUtils.hasText(message.getContent())) {
                continue;
            }
            if ("USER".equalsIgnoreCase(message.getRole())) {
                messages.add(new UserMessage(message.getContent()));
            } else if ("ASSISTANT".equalsIgnoreCase(message.getRole())) {
                messages.add(new AssistantMessage(message.getContent()));
            }
        }
        if (messages.isEmpty()) {
            messages.add(new UserMessage(context.getCommand().getMessage()));
        }
        return messages;
    }

    private List<Msg> buildDirectAnswerMessages(RuntimeContext context) {
        List<Msg> messages = new ArrayList<>();
        for (ConversationMessageEntity message : context.getRecentMessages()) {
            if (message == null || !StringUtils.hasText(message.getContent())) {
                continue;
            }
            if ("USER".equalsIgnoreCase(message.getRole())) {
                messages.add(new UserMessage(message.getContent()));
            } else if ("ASSISTANT".equalsIgnoreCase(message.getRole())) {
                messages.add(new AssistantMessage(message.getContent()));
            }
        }
        if (messages.isEmpty()) {
            messages.add(new UserMessage(context.getCommand().getMessage()));
        }
        return messages;
    }

    private String buildDirectAnswerPrompt(RuntimeContext context) {
        StringBuilder builder = new StringBuilder();
        builder.append(buildDirectAnswerIdentityPrompt(context)).append("\n\n");
        builder.append("""
                【轻量直接回答模式】
                1. 你仍然代表当前用户选择的智能体，不要自称 DirectAnswerAgent、RouterAgent、内部节点或运行模式。
                2. 本轮没有注册工作区工具，请直接回答不依赖工作区读取的问题。
                3. 默认使用中文回答，表达直接、清晰、简洁。
                4. 不要声称已经读取文件、执行命令或检查工作区。
                5. 如果用户问题必须依赖项目文件或运行结果，请说明需要切换到工作区分析流程。
                6. 用户问“你是谁”“介绍一下你自己”时，只介绍当前智能体身份，不要把工作区名称、项目名称或记忆里的项目名当成你的名字或专长。
                """);
        if (context.getActiveMemories() != null && !context.getActiveMemories().isEmpty()) {
            builder.append("\n可参考的长期记忆：\n");
            context.getActiveMemories().stream()
                    .limit(8)
                    .forEach(memory -> builder
                            .append("- ")
                            .append(safe(memory.getMemoryType()))
                            .append(": ")
                            .append(safe(memory.getContent()))
                            .append("\n"));
        }
        return builder.toString();
    }

    private String buildDirectAnswerIdentityPrompt(RuntimeContext context) {
        String agentName = context.getAgent() != null ? context.getAgent().getName() : "";
        String configuredPrompt = context.getAgent() != null ? context.getAgent().getSystemPrompt() : "";
        StringBuilder builder = new StringBuilder();
        builder.append("【当前智能体身份】\n");
        builder.append("- 名称：").append(StringUtils.hasText(agentName) ? agentName : "当前智能体").append("\n");
        if (StringUtils.hasText(configuredPrompt)) {
            builder.append("- 用户配置提示词：").append(configuredPrompt).append("\n");
        } else {
            builder.append("- 默认身份：一个专注、可靠的智能体。\n");
        }
        builder.append("""
                【身份边界】
                1. 智能体身份只来自上面的名称和用户配置提示词。
                2. 当前工作区、项目名、目录名、长期记忆里的项目事实，只能作为任务上下文，不能变成你的名字、品牌、专业领域或自我介绍的一部分。
                3. 除非用户明确要求介绍当前工作区或项目，否则不要在自我介绍里提工作区名称。
                """);
        return builder.toString();
    }

    private String directAnswerAgentName(RuntimeContext context) {
        String name = context.getAgent() != null ? context.getAgent().getName() : null;
        if (!StringUtils.hasText(name)) {
            return "selected-agent";
        }
        String normalized = name.trim().toLowerCase()
                .replaceAll("[^\\p{IsHan}a-z0-9_-]+", "-")
                .replaceAll("^-+|-+$", "");
        return StringUtils.hasText(normalized) ? normalized : "selected-agent";
    }

    /**
     * 补入两次工具路径运行之间的「轻量直答」轮次。
     * 中文注释：直答模式为了省 token 不经过 AgentScope 会话状态，它的问答只落在数据库里；而 AgentState
     * 恢复后只认自己的消息序列，看不到这些轮次。这里以状态里最后一条用户消息为锚点，把数据库中该轮次
     * 之后、本轮之前的直答问答按原顺序补进输入，由框架一并追加进状态，保证跨轮次记忆连续。
     * 锚点按内容匹配且取最近一条；找不到或读取状态失败时不补入，退化为只带当前消息，不影响本轮运行。
     */
    private List<Msg> quickAnswerMessagesSinceLastAgentTurn(RuntimeContext context,
                                                            AgentScopeSessionBinding sessionBinding) {
        List<Msg> bridged = new ArrayList<>();
        List<ConversationMessageEntity> recentMessages = context.getRecentMessages();
        if (!sessionBinding.isEnabled() || sessionBinding.getStateStore() == null
                || recentMessages == null || recentMessages.size() < 2) {
            return bridged;
        }
        try {
            String anchor = lastUserMessageText(sessionBinding);
            if (anchor == null) {
                return bridged;
            }
            int anchorIndex = -1;
            for (int i = recentMessages.size() - 1; i >= 0; i--) {
                ConversationMessageEntity message = recentMessages.get(i);
                if (isRole(message, "USER") && !isCurrentMessage(context, message)
                        && anchor.equals(message.getContent())) {
                    anchorIndex = i;
                    break;
                }
            }
            if (anchorIndex < 0) {
                return bridged;
            }
            // 锚点消息的回答已经在状态里，从它的下一条开始补
            int start = anchorIndex + 1;
            if (start < recentMessages.size() && isRole(recentMessages.get(start), "ASSISTANT")) {
                start++;
            }
            for (int i = start; i < recentMessages.size(); i++) {
                ConversationMessageEntity message = recentMessages.get(i);
                if (isCurrentMessage(context, message)) {
                    break;
                }
                if (!StringUtils.hasText(message.getContent())) {
                    continue;
                }
                if (isRole(message, "USER")) {
                    bridged.add(new UserMessage(message.getContent()));
                } else if (isRole(message, "ASSISTANT")) {
                    bridged.add(new AssistantMessage(message.getContent()));
                }
            }
        } catch (Exception e) {
            log.warn("读取 AgentScope 会话状态失败，本轮不补入直答轮次: {}", e.getMessage());
            return new ArrayList<>();
        }
        if (!bridged.isEmpty()) {
            log.info("会话 {} 补入 {} 条直答轮次消息", context.getConversationId(), bridged.size());
        }
        return bridged;
    }

    /**
     * 读取会话状态里最后一条真实用户消息的文本。压缩摘要与工具结果不算用户消息。
     */
    private String lastUserMessageText(AgentScopeSessionBinding sessionBinding) {
        AgentState state = sessionBinding.getStateStore()
                .get(AgentScopeSessionManager.storeUserId(), sessionBinding.getSessionId(),
                        AGENT_STATE_COMPONENT_ID, AgentState.class)
                .orElse(null);
        if (state == null || state.getContext() == null) {
            return null;
        }
        List<Msg> contextMessages = state.getContext();
        for (int i = contextMessages.size() - 1; i >= 0; i--) {
            Msg message = contextMessages.get(i);
            if (MsgRole.USER.equals(message.getRole())
                    && !ConversationCompactor.SUMMARY_MSG_NAME.equals(message.getName())) {
                return message.getTextContent();
            }
        }
        return null;
    }

    private boolean isRole(ConversationMessageEntity message, String role) {
        return message != null && role.equalsIgnoreCase(message.getRole());
    }

    private boolean isCurrentMessage(RuntimeContext context, ConversationMessageEntity message) {
        return message != null && context.getUserMessageId() != null
                && Objects.equals(context.getUserMessageId(), message.getId());
    }

    private void emitSessionBindingStarted(RuntimeContext context, RuntimeEventSink sink) {
        sink.emit(RuntimeEvent.of(context.getRunId(), context.getTraceId(), RuntimeEventType.RUN_STATUS_CHANGED,
                "AgentScope 状态绑定中", "正在连接并检查 AgentScope 状态存储",
                Map.of("sessionType", safe(context.getAgentScopeSessionType())), elapsedMs(context.getRunStartedNanos())));
    }

    private void emitSessionLoaded(RuntimeContext context, RuntimeEventSink sink,
                                   AgentScopeSessionBinding binding, long elapsedMs) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("enabled", binding.isEnabled());
        metadata.put("type", binding.getType());
        metadata.put("stateExists", binding.isStateExists());
        metadata.put("sessionKey", context.getAgentScopeSessionKey());
        metadata.put("inputStrategy", binding.isEnabled() && binding.isStateExists()
                ? "CURRENT_MESSAGE_ONLY"
                : "DATABASE_HISTORY_BOOTSTRAP");

        String content = binding.isEnabled()
                ? "已绑定 AgentScope Session，内部 AgentState 将由 " + binding.getType() + " 恢复和保存"
                : "未启用 AgentScope Session，本轮只使用数据库外部上下文";
        sink.emit(RuntimeEvent.of(context.getRunId(), context.getTraceId(), RuntimeEventType.CONTEXT_LOADED,
                "AgentScope 状态加载完成", content, metadata, elapsedMs));
    }

    private String inputText(RuntimeContext context) {
        if (context.isAgentScopeSessionEnabled() && context.isAgentScopeStateExists()) {
            return "USER: " + context.getCommand().getMessage();
        }

        StringBuilder sb = new StringBuilder();
        for (ConversationMessageEntity message : context.getRecentMessages()) {
            if (message != null && message.getContent() != null) {
                sb.append(message.getRole()).append(": ").append(message.getContent()).append("\n");
            }
        }
        return sb.toString();
    }

    private String directAnswerInputText(RuntimeContext context) {
        StringBuilder sb = new StringBuilder();
        for (ConversationMessageEntity message : context.getRecentMessages()) {
            if (message != null && message.getContent() != null) {
                sb.append(message.getRole()).append(": ").append(message.getContent()).append("\n");
            }
        }
        if (sb.length() == 0) {
            sb.append("USER: ").append(context.getCommand().getMessage());
        }
        return sb.toString();
    }

    private long directAnswerTimeoutSeconds(RuntimeContext context) {
        int timeoutSeconds = context.getTimeoutSeconds();
        if (timeoutSeconds <= 0) {
            return 60;
        }
        return Math.min(timeoutSeconds, 60);
    }

    private String safe(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private long elapsedMs(long startedNanos) {
        if (startedNanos <= 0) {
            return 0;
        }
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }
}
