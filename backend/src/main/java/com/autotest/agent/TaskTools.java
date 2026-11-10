package com.autotest.agent;

import com.autotest.config.PackageSchema;
import com.autotest.common.PageResult;
import com.autotest.dto.request.TaskCreateRequest;
import com.autotest.dto.request.TaskQueryRequest;
import com.autotest.entity.Script;
import com.autotest.entity.ScriptVersion;
import com.autotest.entity.Task;
import com.autotest.entity.TaskServer;
import com.autotest.entity.TaskStep;
import com.autotest.entity.TestResult;
import com.autotest.mapper.ScriptMapper;
import com.autotest.mapper.ScriptVersionMapper;
import com.autotest.mapper.TaskMapper;
import com.autotest.mapper.TaskServerMapper;
import com.autotest.mapper.TaskStepMapper;
import com.autotest.mapper.TestResultMapper;
import com.autotest.service.LogCacheService;
import com.autotest.service.TaskService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.autotest.agent.CatalogTools.error;
import static com.autotest.agent.CatalogTools.result;

/**
 * 面向智能体的任务提交、等待与结果读取工具。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TaskTools {

    private static final Set<String> TERMINAL_TASK = Set.of(
            "completed", "completed_with_errors", "failed", "cancelled");
    private static final Set<String> KNOWN_TASK_STATUS = Set.of(
            "pending", "running", "completed", "completed_with_errors", "failed", "cancelled");
    private static final int DEFAULT_LOG_CHARS = 8000;
    /** 一轮最多等多久。语义上 wait 类工具只负责「确认任务起来了 + 顺手接住一个短任务」，
     *  跑完没跑完不是它的职责，所以这个值只按任务常见耗时量级定，不去算调用方超时的算术。
     *  PipelineTools 的 wait_for_pipeline_run 共用这两个值 */
    static final int DEFAULT_WAIT_SECONDS = 20;
    static final int MAX_WAIT_SECONDS = 60;

    private final TaskService taskService;
    private final TaskMapper taskMapper;
    private final TaskStepMapper taskStepMapper;
    private final TaskServerMapper taskServerMapper;
    private final ScriptMapper scriptMapper;
    private final ScriptVersionMapper scriptVersionMapper;
    private final TestResultMapper testResultMapper;
    private final LogCacheService logCacheService;

    @McpTool(name = "list_tasks", description = "按条件查历史任务，id 倒序。想找回「这个脚本包上次在哪台机器跑得怎么样」用它，"
            + "不需要有人把 taskId 递过来。可按 scriptId、serverId、status、名称关键字过滤，limit 默认 20、上限 100。"
            + "返回 id、名称、scriptId/scriptName/scriptVersion、status、执行模式、timeout（毫秒）、"
            + "serverIds、serverCount/successCount/failCount/runningCount 与 createdAt/startedAt/finishedAt。"
            + "拿到 id 后走 get_task_result 与 get_step_log。它与界面列表同源：发现 status=completed 但有失败主机时"
            + "会顺手改成 completed_with_errors 并写库，所以标成非只读。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false,
                    idempotentHint = true,
                    title = "列出历史任务"))
    public Map<String, Object> listTasks(
            @McpToolParam(required = false, description = "按脚本包 id 过滤，来自 list_scripts") Long scriptId,
            @McpToolParam(required = false, description = "只查关联了这台服务器的任务") Long serverId,
            @McpToolParam(required = false, description = "按状态过滤：pending/running/completed/completed_with_errors/failed/cancelled") String status,
            @McpToolParam(required = false, description = "按任务名称模糊过滤，不区分大小写") String keyword,
            @McpToolParam(required = false, description = "最多返回多少条，默认 20，上限 100") Integer limit) {

        if (status != null && !status.isBlank() && !KNOWN_TASK_STATUS.contains(status.trim())) {
            return error("PARAM_INVALID", "status 取值非法: " + status + "；合法值见 " + KNOWN_TASK_STATUS);
        }
        int max = limit == null || limit <= 0 ? 20 : Math.min(limit, 100);

        TaskQueryRequest req = new TaskQueryRequest();
        req.setScriptId(scriptId);
        req.setServerId(serverId);
        req.setStatus(status == null || status.isBlank() ? null : status.trim());
        req.setName(keyword == null || keyword.isBlank() ? null : keyword.trim());
        req.setPage(1);
        req.setSize(max);

        PageResult<Task> page = taskService.listTasks(req);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Task t : page.getItems()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", t.getId());
            item.put("name", t.getName());
            item.put("scriptId", t.getScriptId());
            item.put("scriptName", t.getScriptName());
            item.put("scriptVersion", t.getScriptVersion());
            item.put("status", t.getStatus());
            item.put("executionMode", t.getExecutionMode());
            item.put("timeout", t.getTimeout());
            item.put("serverIds", findTaskServers(t.getId()));
            item.put("serverCount", t.getServerCount());
            item.put("successCount", t.getSuccessCount());
            item.put("failCount", t.getFailCount());
            item.put("runningCount", t.getRunningCount());
            item.put("createdAt", t.getCreatedAt());
            item.put("startedAt", t.getStartedAt());
            item.put("finishedAt", t.getFinishedAt());
            items.add(item);
        }

        Map<String, Object> out = result("tasks", items, "count", items.size(),
                "total", page.getTotal(),
                "next", "get_task_result 取步骤与 parsed_result，get_step_log 读日志");
        if (items.isEmpty()) {
            out.put("hint", "没有匹配的任务；确认过滤条件时可以先只传 scriptId");
        }
        return out;
    }

    @McpTool(name = "run_test", description = "创建并立即执行一个测试任务（等价于先 POST /tasks 再 POST /tasks/{id}/execute）。"
            + "返回 taskId，执行是异步的：用 wait_for_task 看它起来了没（一轮最多 60 秒，没结束就说明在正常跑，"
            + "不必连续等）、get_task_result 取结果。"
            + "参数必须先经 get_script_contract 获取：sharedParams 是所有步骤共享的参数，stepParams 按步骤名覆盖同名共享参数。"
            + "共享参数和步骤参数都受契约校验：required=true 且生效取值仍为空时返回 PARAM_REQUIRED，"
            + "取值不在 options 内返回 PARAM_NOT_IN_OPTIONS，"
            + "步骤维度的问题项带 step 字段，两种都带 problems 明细，不会创建任务。"
            + "生效优先级是 步骤提交值 > 步骤声明的默认值（规范键 default，历史别名 defaultValue） > 共享参数提交值 > 共享参数声明的 default；"
            + "没提交的键由脚本包声明的默认值兜底注入，显式传空串则按空值下发。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false,
                    idempotentHint = false, title = "提交并执行测试任务"))
    public Map<String, Object> runTest(
            @McpToolParam(description = "脚本包 id") Long scriptId,
            @McpToolParam(description = "目标服务器 id 列表；-1 表示在平台本机执行") List<Long> serverIds,
            @McpToolParam(required = false, description = "共享参数，键为参数名；没带的键回落到脚本包 parameters[].default") Map<String, Object> sharedParams,
            @McpToolParam(required = false, description = "步骤参数，形如 {\"step_1\": {\"MODE\": \"server\"}}，优先级高于共享参数与步骤默认值；按 steps.<步骤名>.params 的 required/options 校验，_BACKGROUND 除外")
            Map<String, Map<String, Object>> stepParams,
            @McpToolParam(required = false, description = "任务名称，默认 agent-<scriptId>-<时间戳>") String name,
            @McpToolParam(required = false, description = "超时毫秒；不传则按脚本包 defaultTimeoutSeconds 换算，最终默认 24 小时") Integer timeout,
            @McpToolParam(required = false, description = "失败策略：continue 或 stop，默认 continue") String failureStrategy,
            @McpToolParam(required = false, description = "是否采集指标，默认 false") Boolean collectEnabled,
            @McpToolParam(required = false, description = "幂等键；同名任务仍处于 pending/running 时直接复用，不重复提交") String idempotencyKey) {

        if (serverIds == null || serverIds.isEmpty()) {
            return error("PARAM_INVALID", "serverIds 不能为空（-1 表示平台本机执行）");
        }
        Script script = scriptMapper.selectById(scriptId);
        if (script == null) {
            return error("SCRIPT_NOT_FOUND", "脚本不存在: " + scriptId);
        }

        // 先按脚本契约校验，避免创建出必然失败的半成品任务
        List<Map<String, Object>> paramProblems =
                taskService.checkParams(scriptId, script.getCurrentVersion(), sharedParams, stepParams);
        if (!paramProblems.isEmpty()) {
            Map<String, Object> first = paramProblems.get(0);
            Map<String, Object> out = error(String.valueOf(first.get("code")),
                    String.valueOf(first.get("message")));
            out.put("problems", paramProblems);
            out.put("next", "get_script_contract");
            return out;
        }

        String taskName = resolveName(name, scriptId, idempotencyKey);

        Task reused = findActiveByName(taskName);
        if (reused != null) {
            return result("ok", true, "reused", true, "taskId", reused.getId(),
                    "name", taskName, "status", reused.getStatus(),
                    "next", "wait_for_task");
        }

        List<Long> conflicting = findTasksUsingServers(serverIds);
        if (!conflicting.isEmpty()) {
            return error("BUSY", "这些服务器上已有 pending/running 任务，SQLite 连接池与 SSH 池不足以并行: "
                    + conflicting);
        }

        TaskCreateRequest req = new TaskCreateRequest();
        req.setName(taskName);
        req.setDescription("由智能体通过 MCP 提交");
        req.setScriptId(scriptId);
        req.setScriptVersion(script.getCurrentVersion());
        req.setServerIds(serverIds);
        req.setSharedParams(sharedParams == null ? new LinkedHashMap<>() : sharedParams);
        req.setStepParams(stepParams == null ? new LinkedHashMap<>() : stepParams);
        req.setStepServerMapping(expandStepServerMapping(scriptId, script.getCurrentVersion(), serverIds));
        req.setExecutionMode("immediate");
        req.setParallelMode("sequential");
        req.setMaxParallel(1);
        req.setFailureStrategy(failureStrategy == null ? "continue" : failureStrategy);
        req.setCollectEnabled(Boolean.TRUE.equals(collectEnabled));
        req.setTimeout(timeout != null ? timeout : defaultTimeoutMs(script));

        Task created = taskService.createTask(req);
        try {
            taskService.executeTask(created.getId());
        } catch (Exception e) {
            log.warn("任务 {} 触发执行失败: {}", created.getId(), e.getMessage());
            return error("INTERNAL", "任务已创建但未能启动: taskId=" + created.getId() + " - " + e.getMessage());
        }
        return result("ok", true, "reused", false, "taskId", created.getId(), "name", taskName,
                "scriptId", scriptId, "scriptVersion", script.getCurrentVersion(),
                "serverIds", serverIds, "status", "running", "next", "wait_for_task");
    }

    @McpTool(name = "wait_for_task", description = "看任务跑到哪一步了，最多阻塞 maxWaitSeconds（默认 20，上限 60）。"
            + "到终态返回 finished=true 与结果概览；还没到就返回 finished=false、status=running，"
            + "外加 message「任务正在正常执行中」与 progress（几步完成、当前在跑哪个步骤）。"
            + "**没到终态时不要连续调用我来等结束**：真机测试动辄几十分钟到几小时，"
            + "循环等待只会把上下文刷满、什么也等不到。这一轮的用处是确认任务确实起来了、没在参数或连接上立刻死掉，"
            + "以及接住几分钟内能跑完的小任务；之后该交付就交付，回头用 list_tasks 找回 taskId、"
            + "用 get_task_result 看当前状态、用 get_step_log 看日志有没有新增（判断是否卡住靠这个，不靠反复 wait）。"
            + "默认 20 秒、上限 60 秒按任务常见耗时量级定的：够确认任务起来了、够接住一个几分钟内的小任务，"
            + "再久就没必要占着这一轮了。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true,
                    title = "查看任务进展"))
    public Map<String, Object> waitForTask(
            @McpToolParam(description = "任务 id") Long taskId,
            @McpToolParam(required = false, description = "最多等待秒数，默认 20，上限 60") Integer maxWaitSeconds) {

        int budget = maxWaitSeconds == null || maxWaitSeconds <= 0
                ? DEFAULT_WAIT_SECONDS : Math.min(maxWaitSeconds, MAX_WAIT_SECONDS);
        long deadline = System.currentTimeMillis() + budget * 1000L;

        Task task = loadTask(taskId);
        if (task == null) {
            return error("TASK_NOT_FOUND", "任务不存在: " + taskId);
        }
        while (!TERMINAL_TASK.contains(nz(task.getStatus())) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            task = loadTask(taskId);
            if (task == null) {
                return error("TASK_NOT_FOUND", "任务在等待期间消失: " + taskId);
            }
        }

        boolean finished = TERMINAL_TASK.contains(nz(task.getStatus()));
        Map<String, Object> out = summarize(task);
        out.put("finished", finished);
        out.put("waitedSeconds", budget - (int) Math.max(0, (deadline - System.currentTimeMillis()) / 1000));
        if (finished) {
            out.put("next", "get_task_result");
            return out;
        }

        // 没到终态：把「在正常跑，别再等我」说清楚，别让智能体把自己循环掉
        out.put("message", "任务正在正常执行中（" + elapsedText(task) + "），本轮 " + budget
                + " 秒到点就先返回；不需要连续调用 wait_for_task 等它结束");
        out.put("progress", describeProgress(out.get("steps")));
        out.put("next", "交付当前结论；稍后复查用 get_task_result，找回任务用 list_tasks");
        out.put("note", "怀疑卡住时用 get_step_log 看日志有没有新增，比再等一轮有用");
        return out;
    }

    private static String elapsedText(Task task) {
        LocalDateTime started = task.getStartedAt();
        if (started == null) {
            return "尚未开始，状态 " + nz(task.getStatus());
        }
        long seconds = java.time.Duration.between(started, LocalDateTime.now()).toSeconds();
        if (seconds < 60) {
            return "已跑 " + seconds + " 秒";
        }
        long minutes = seconds / 60;
        return minutes < 60 ? "已跑 " + minutes + " 分钟" : "已跑 " + (minutes / 60) + " 小时 " + (minutes % 60) + " 分钟";
    }

    /** 从 summarize 已经算好的步骤概览里压一句人话出来，省得智能体自己数 */
    @SuppressWarnings("unchecked")
    private static String describeProgress(Object stepsNode) {
        if (!(stepsNode instanceof List)) {
            return null;
        }
        List<Map<String, Object>> steps = (List<Map<String, Object>>) stepsNode;
        int done = 0;
        List<String> active = new ArrayList<>();
        for (Map<String, Object> s : steps) {
            String st = String.valueOf(s.get("status"));
            if ("success".equals(st) || "failed".equals(st) || "skipped".equals(st) || "cancelled".equals(st)) {
                done++;
            } else if ("running".equals(st)) {
                active.add(s.get("displayName") + "@" + s.get("serverName"));
            }
        }
        StringBuilder sb = new StringBuilder("步骤 ").append(done).append('/').append(steps.size()).append(" 已结束");
        if (!active.isEmpty()) {
            sb.append("，正在跑 ").append(String.join("、", active));
        }
        return sb.toString();
    }

    @McpTool(name = "get_task_result", description = "取任务的结构化结果：每个步骤的状态、退出码、失败归因"
            + "（reason_code / failure_phase / is_retryable / retry_after_seconds）、产物清单与日志长度。"
            + "分析结果从这里开始，需要看日志再用 get_step_log。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true,
                    title = "取任务结果"))
    public Map<String, Object> getTaskResult(
            @McpToolParam(description = "任务 id") Long taskId) {

        Task task = loadTask(taskId);
        if (task == null) {
            return error("TASK_NOT_FOUND", "任务不存在: " + taskId);
        }
        Map<String, Object> out = summarize(task);
        out.put("sharedParams", task.getSharedParams());
        return out;
    }

    @McpTool(name = "get_step_log", description = "分段读取步骤日志，避免一次返回超大文本。"
            + "不传 fromChar 时返回结尾 maxChars 个字符；传了则从该位置往后读。返回 nextFromChar 用于续读。"
            + "只传 stepId 就够了（步骤 id 全局唯一，不需要 taskId 限定范围）；"
            + "按步骤名定位才需要 taskId，多机同名步骤再加 serverId。"
            + "只给 taskId 时，优先取第一个失败步骤，否则取第一步。"
            + "步骤还在跑时日志读的是内存实时缓冲（source=cache）：那份缓冲按 taskId 聚合，"
            + "切不出本步骤，也不切服务器；返回的 scope=task 与 note 会说明这点。"
            + "步骤进入终态后一律读数据库（source=database），task_step.output 是步骤结束才落库的，"
            + "跑中读不到本步骤独有的历史属于预期。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true,
                    title = "读取步骤日志"))
    public Map<String, Object> getStepLog(
            @McpToolParam(required = false, description = "任务 id；按 stepId 取日志时不用传") Long taskId,
            @McpToolParam(required = false, description = "步骤 id，单独传它即可定位") Long stepId,
            @McpToolParam(required = false, description = "步骤名，如 configure_network；用它定位时需要 taskId") String stepName,
            @McpToolParam(required = false, description = "服务器 id，多机同名步骤用它区分") Long serverId,
            @McpToolParam(required = false, description = "起始字符下标，用于续读") Integer fromChar,
            @McpToolParam(required = false, description = "最多返回字符数，默认 8000，上限 40000") Integer maxChars) {

        TaskStep step;
        if (taskId == null && stepId != null) {
            step = taskStepMapper.selectById(stepId);
        } else if (taskId == null) {
            return error("PARAM_INVALID", "需要 taskId 限定范围，或者直接给 stepId（步骤 id 全局唯一）");
        } else {
            step = findStep(taskId, stepId, stepName, serverId);
        }
        if (step == null) {
            return error("STEP_NOT_FOUND", "未找到步骤: taskId=" + taskId + ", stepId=" + stepId
                    + ", stepName=" + stepName + ", serverId=" + serverId);
        }
        // 步骤没跑完时 task_step.output 还是空的（执行器在步骤结束才一次性落库，见
        // TaskExecutionService 的 setOutput 调用点），唯一有实时的地方是 LogCacheService 那份缓冲
        Long ownerTaskId = step.getTaskId() != null ? step.getTaskId() : taskId;
        String status = nz(step.getStatus());
        String cached = ownerTaskId != null && ("running".equals(status) || "pending".equals(status))
                ? logCacheService.getLog(ownerTaskId) : null;
        boolean fromCache = cached != null && !cached.isEmpty();
        // PTY 回显带 \r，落库那份是按行去掉的，这里对齐，免得跑中和跑完读到两种文本
        String output = fromCache ? cached.replace("\r", "") : (step.getOutput() == null ? "" : step.getOutput());
        int cap = maxChars == null || maxChars <= 0 ? DEFAULT_LOG_CHARS : Math.min(maxChars, 40000);

        int start;
        if (fromChar != null && fromChar >= 0) {
            start = Math.min(fromChar, output.length());
        } else {
            start = Math.max(0, output.length() - cap);
        }
        int end = Math.min(output.length(), start + cap);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stepId", step.getId());
        out.put("stepName", step.getStepName());
        out.put("serverId", step.getServerId());
        out.put("status", step.getStatus());
        out.put("exitCode", step.getExitCode());
        out.put("errorMessage", step.getErrorMessage());
        out.put("source", fromCache ? "cache" : "database");
        if (fromCache) {
            out.put("scope", "task");
            out.put("note", "任务还在跑，日志取自内存缓存：那份缓冲按 taskId 聚合，"
                    + "含已完成步骤的输出，切不出本步骤独有内容；步骤结束后请以 source=database 为准");
        }
        out.put("totalChars", output.length());
        out.put("fromChar", start);
        out.put("nextFromChar", end < output.length() ? end : null);
        out.put("truncated", start > 0 || end < output.length());
        out.put("text", output.substring(start, end));
        return out;
    }

    @McpTool(name = "cancel_task", description = "取消正在执行的任务（终止远端进程）。必须显式传 confirm=true。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = true,
                    idempotentHint = false, title = "取消任务"))
    public Map<String, Object> cancelTask(
            @McpToolParam(description = "任务 id") Long taskId,
            @McpToolParam(description = "确认取消，必须为 true") Boolean confirm) {

        if (!Boolean.TRUE.equals(confirm)) {
            return error("CONFIRM_REQUIRED", "取消任务需要显式 confirm=true");
        }
        Task task = loadTask(taskId);
        if (task == null) {
            return error("TASK_NOT_FOUND", "任务不存在: " + taskId);
        }
        if (TERMINAL_TASK.contains(nz(task.getStatus()))) {
            return error("ALREADY_TERMINAL", "任务已结束，无需取消: " + task.getStatus());
        }
        taskService.cancelTask(taskId);
        Task after = loadTask(taskId);
        return result("ok", true, "taskId", taskId, "status", after == null ? null : after.getStatus());
    }

    @McpTool(name = "retry_task", description = "整个任务重试（重置步骤状态后重新执行）。必须显式传 confirm=true。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = true,
                    idempotentHint = false, title = "重试整个任务"))
    public Map<String, Object> retryTask(
            @McpToolParam(description = "任务 id") Long taskId,
            @McpToolParam(description = "确认重试，必须为 true") Boolean confirm) {

        if (!Boolean.TRUE.equals(confirm)) {
            return error("CONFIRM_REQUIRED", "重试任务需要显式 confirm=true");
        }
        List<Long> conflicting = findTasksUsingServers(findTaskServers(taskId));
        conflicting.removeIf(id -> id.equals(taskId));
        if (!conflicting.isEmpty()) {
            return error("BUSY", "同一批服务器上还有其它活动任务: " + conflicting);
        }
        taskService.retryTask(taskId);
        Task after = loadTask(taskId);
        return result("ok", true, "taskId", taskId, "status", after == null ? null : after.getStatus(),
                "next", "wait_for_task");
    }

    @McpTool(name = "retry_step", description = "只重试任务里的单个步骤；cascade=true 时连带重跑下游步骤。"
            + "适合定位到具体失败步骤后做最小重跑。必须显式传 confirm=true。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = true,
                    idempotentHint = false, title = "重试单个步骤"))
    public Map<String, Object> retryStep(
            @McpToolParam(description = "任务 id") Long taskId,
            @McpToolParam(description = "步骤 id，来自 get_task_result") Long stepId,
            @McpToolParam(required = false, description = "是否连带重跑下游步骤，默认 false") Boolean cascade,
            @McpToolParam(description = "确认重试，必须为 true") Boolean confirm) {

        if (!Boolean.TRUE.equals(confirm)) {
            return error("CONFIRM_REQUIRED", "重试步骤需要显式 confirm=true");
        }
        try {
            Map<String, Object> raw = taskService.retryStep(taskId, stepId, Boolean.TRUE.equals(cascade));
            return result("ok", true, "taskId", taskId, "stepId", stepId, "result", raw,
                    "next", "wait_for_task");
        } catch (Exception e) {
            return error("INTERNAL", "重试步骤失败: " + e.getMessage());
        }
    }

    @McpTool(name = "get_test_results", description = "读测试结果（test_results 表）：一台主机一次执行产出的那份结果 —— "
            + "pass/fail、总分、耗时、按 parseRule 解析出的指标 parsedData、产物 artifacts。"
            + "get_task_result 给的是任务与步骤的执行状态，这一份才是「这次测试量出了什么数」。"
            + "按 taskId 取该任务的全部结果行（每台主机一行），或用 testResultId 取单行。"
            + "注意 test_results 没有步骤归属列：同一台主机出现多行，说明有多个步骤开了结果收集，"
            + "事后分不清哪行来自哪一步（新导入的包会被 RESULT_COLLECTOR_MULTIPLE 拒）。"
            + "overallScore 与 metrics 两列目前没有任何写手、全库为空（指标子系统待重做），"
            + "真正有内容的是 parsedData、exitCode、durationMs 与 artifacts。",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false,
                    idempotentHint = true, title = "读测试结果"))
    public Map<String, Object> getTestResults(
            @McpToolParam(required = false, description = "任务 id，来自 run_test 或 get_pipeline_run") Long taskId,
            @McpToolParam(required = false, description = "单条结果 id；给了它就只返回这一条") Long testResultId,
            @McpToolParam(required = false, description = "最多返回多少行，默认 50") Integer limit,
            @McpToolParam(required = false, description = "是否带原始输出 rawOutput/rawError，默认只给字符数") Boolean includeRaw) {

        boolean withRaw = Boolean.TRUE.equals(includeRaw);
        int max = limit == null || limit <= 0 ? 50 : Math.min(limit, 200);

        if (testResultId != null) {
            TestResult one = testResultMapper.selectById(testResultId);
            if (one == null) {
                return error("TEST_RESULT_NOT_FOUND", "测试结果不存在: " + testResultId);
            }
            return result("ok", true, "testResult", toResultView(one, withRaw),
                    "next", "get_task_result");
        }
        if (taskId == null) {
            return error("PARAM_INVALID", "需要 taskId 或 testResultId 之一；"
                    + "taskId 来自 run_test / get_pipeline_run 的子任务，testResultId 来自本工具上一次返回的行 id");
        }
        if (taskMapper.selectById(taskId) == null) {
            return error("TASK_NOT_FOUND", "任务不存在: " + taskId);
        }
        List<TestResult> rows = testResultMapper.selectList(new LambdaQueryWrapper<TestResult>()
                .eq(TestResult::getTaskId, taskId).orderByAsc(TestResult::getId));
        List<Map<String, Object>> views = new ArrayList<>();
        for (TestResult row : rows) {
            if (views.size() >= max) {
                break;
            }
            views.add(toResultView(row, withRaw));
        }
        Map<String, Object> out = result("ok", true, "taskId", taskId, "testResults", views,
                "count", views.size(), "next", "get_task_result");
        if (rows.size() > max) {
            out.put("truncated", rows.size() - max);
        }
        if (views.isEmpty()) {
            out.put("note", "这个任务还没有测试结果行：步骤可能都没开 resultParser/resultCollector，"
                    + "或者还没执行完（先 wait_for_task）");
        }
        return out;
    }

    private Map<String, Object> toResultView(TestResult row, boolean withRaw) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("testResultId", row.getId());
        m.put("taskId", row.getTaskId());
        m.put("scriptName", row.getScriptName());
        m.put("serverId", row.getServerId());
        m.put("serverName", row.getServerName());
        m.put("result", row.getResult());
        m.put("resultReason", row.getResultReason());
        m.put("overallScore", row.getOverallScore());
        m.put("exitCode", row.getExitCode());
        m.put("durationMs", row.getDurationMs());
        m.put("startedAt", row.getStartedAt());
        m.put("finishedAt", row.getFinishedAt());
        m.put("metrics", row.getMetrics());
        m.put("parsedData", row.getParsedData());
        m.put("artifacts", row.getOutputFiles() == null ? List.of() : new ArrayList<>(row.getOutputFiles().keySet()));
        m.put("rawOutputChars", row.getRawOutput() == null ? 0 : row.getRawOutput().length());
        if (withRaw) {
            m.put("rawOutput", row.getRawOutput());
            m.put("rawError", row.getRawError());
        }
        return m;
    }

    // ==================== 内部方法 ====================

    private Task loadTask(Long taskId) {
        // selectById 已按 @TableName(autoResultMap = true) 应用 JSON 列的 TypeHandler，
        // sharedParams / stepParams 能直接反序列化成 Map
        return taskMapper.selectById(taskId);
    }

    private Map<String, Object> summarize(Task task) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", task.getId());
        out.put("name", task.getName());
        out.put("scriptId", task.getScriptId());
        out.put("scriptVersion", task.getScriptVersion());
        out.put("status", task.getStatus());
        out.put("startedAt", task.getStartedAt());
        out.put("finishedAt", task.getFinishedAt());

        List<Map<String, Object>> servers = new ArrayList<>();
        for (TaskServer ts : taskServerMapper.selectList(new LambdaQueryWrapper<TaskServer>()
                .eq(TaskServer::getTaskId, task.getId()))) {
            servers.add(result("serverId", ts.getServerId(), "overallStatus", ts.getOverallStatus()));
        }
        out.put("servers", servers);

        List<TaskStep> stepRows = taskStepMapper.findByTaskIdWithServer(task.getId());
        Map<String, Integer> stepSummary = new LinkedHashMap<>();
        List<Map<String, Object>> steps = new ArrayList<>();
        for (TaskStep s : stepRows) {
            stepSummary.merge(s.getStatus() == null ? "unknown" : s.getStatus(), 1, Integer::sum);
            FailureClassifier.Verdict verdict = FailureClassifier.classify(s);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stepId", s.getId());
            item.put("stepName", s.getStepName());
            item.put("displayName", s.getDisplayName());
            item.put("serverId", s.getServerId());
            item.put("serverName", s.getServerName());
            item.put("status", s.getStatus());
            item.put("exitCode", s.getExitCode());
            item.put("reason_code", verdict.reasonCode());
            item.put("failure_phase", verdict.failurePhase());
            item.put("is_retryable", verdict.retryable());
            item.put("retry_after_seconds", verdict.retryAfterSeconds());
            item.put("error_message", s.getErrorMessage());
            item.put("parsed_result", s.getParsedResult());
            item.put("log_chars", s.getOutput() == null ? 0 : s.getOutput().length());
            List<String> artifacts = new ArrayList<>();
            if (s.getOutputFiles() != null) {
                for (Map<String, Object> f : s.getOutputFiles()) {
                    Object n = f.get("name");
                    if (n != null) {
                        artifacts.add(String.valueOf(n));
                    }
                }
            }
            item.put("artifacts", artifacts);
            steps.add(item);
        }
        out.put("stepSummary", stepSummary);
        out.put("steps", steps);
        return out;
    }

    private TaskStep findStep(Long taskId, Long stepId, String stepName, Long serverId) {
        List<TaskStep> steps = taskStepMapper.findByTaskIdWithServer(taskId);
        if (stepId == null && stepName == null && serverId == null) {
            TaskStep first = null;
            for (TaskStep s : steps) {
                if (first == null) {
                    first = s;
                }
                if ("failed".equals(s.getStatus()) || "error".equals(s.getStatus())) {
                    return s;
                }
            }
            return first;
        }
        for (TaskStep s : steps) {
            if (stepId != null && stepId.equals(s.getId())) {
                return s;
            }
            if (stepId == null && stepName != null && stepName.equals(s.getStepName())) {
                if (serverId == null || serverId.equals(s.getServerId())) {
                    return s;
                }
            }
        }
        return null;
    }

    private Task findActiveByName(String name) {
        List<Task> found = taskMapper.selectList(new LambdaQueryWrapper<Task>()
                .eq(Task::getName, name)
                .in(Task::getStatus, List.of("pending", "running")));
        return found.isEmpty() ? null : found.get(0);
    }

    /** 同一台机器上跑两个任务会争用 SSH 会话与主机状态，提交前先挡掉 */
    private List<Long> findTasksUsingServers(List<Long> serverIds) {
        List<Long> conflicts = new ArrayList<>();
        for (Task task : taskMapper.selectList(new LambdaQueryWrapper<Task>()
                .in(Task::getStatus, List.of("pending", "running")))) {
            List<TaskServer> bound = taskServerMapper.selectList(new LambdaQueryWrapper<TaskServer>()
                    .eq(TaskServer::getTaskId, task.getId()));
            for (TaskServer ts : bound) {
                if (serverIds.contains(ts.getServerId()) && !conflicts.contains(task.getId())) {
                    conflicts.add(task.getId());
                    break;
                }
            }
        }
        return conflicts;
    }

    private List<Long> findTaskServers(Long taskId) {
        List<Long> ids = new ArrayList<>();
        for (TaskServer ts : taskServerMapper.selectList(new LambdaQueryWrapper<TaskServer>()
                .eq(TaskServer::getTaskId, taskId))) {
            ids.add(ts.getServerId());
        }
        return ids;
    }

    private String resolveName(String name, Long scriptId, String idempotencyKey) {
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            return "agent-" + scriptId + "-" + idempotencyKey.trim();
        }
        return "agent-" + scriptId + "-" + System.currentTimeMillis();
    }

    /**
     * 把任务级 serverIds 展开成每个步骤的服务器映射。
     * <p>
     * 界面编辑任务时「步骤-执行服务器」只读 tasks.step_server_mapping 这一列，缺它的任务在编辑页
     * 显示成没选服务器，还会被完整性校验拦住不让保存。展开成「每个步骤都跑在这些服务器上」，
     * 与执行器「没有映射就在全部服务器上跑」的兜底等价，不改变执行行为。
     * 步骤名取脚本版本里声明的顺序，_meta 不参与执行所以跳过；没有步骤的脚本用 "default"，
     * 与 executeDefaultStep 写 task_steps 的 step_name 以及编辑页的兜底步骤名一致。
     */
    private Map<String, List<Object>> expandStepServerMapping(Long scriptId, String version, List<Long> serverIds) {
        List<String> stepNames = new ArrayList<>();
        ScriptVersion scriptVersion = scriptVersionMapper.selectOne(new LambdaQueryWrapper<ScriptVersion>()
                .eq(ScriptVersion::getScriptId, scriptId)
                .eq(ScriptVersion::getVersion, version));
        if (scriptVersion != null && scriptVersion.getSteps() != null) {
            for (String stepName : scriptVersion.getSteps().keySet()) {
                if (!PackageSchema.META_STEP.equals(stepName)) {
                    stepNames.add(stepName);
                }
            }
        }
        if (stepNames.isEmpty()) {
            stepNames.add("default");
        }

        Map<String, List<Object>> mapping = new LinkedHashMap<>();
        for (String stepName : stepNames) {
            mapping.put(stepName, new ArrayList<>(serverIds));
        }
        return mapping;
    }

    /** scripts.default_timeout 单位是秒，tasks.timeout 单位是毫秒 */
    private static int defaultTimeoutMs(Script script) {
        Integer sec = script.getDefaultTimeout();
        if (sec == null || sec <= 0) {
            return 86400000;
        }
        return sec > 86400 ? 86400000 : sec * 1000;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
