package com.srm.modules.agent.controller;

import cn.hutool.json.JSONUtil;
import com.srm.common.Result;
import com.srm.common.exception.BusinessException;
import com.srm.common.util.UserContext;
import com.srm.modules.agent.dto.AgentChatDTO;
import com.srm.modules.agent.dto.ChatMessage;
import com.srm.modules.agent.service.AgentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/**
 * 内生智能采购助手（Spring AI 内嵌），替代原 Python Agent HTTP 透传。
 * SSE 协议与前端保持一致：data: {"content": "..."} / data: {"done": true}
 */
@Slf4j
@Tag(name = "AI智能采购助手")
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

    private final AgentService agentService;

    @Operation(summary = "智能采购对话（非流式）")
    @PostMapping("/chat")
    public Result<String> chat(@RequestBody AgentChatDTO request) {
        return Result.ok(agentService.chat(request.getQuery(), request.getSessionId(), UserContext.getUserId()));
    }

    @Operation(summary = "智能采购对话（SSE流式）")
    @PostMapping("/chat/stream")
    public void chatStream(@RequestBody AgentChatDTO request, HttpServletResponse response) throws IOException {
        Long userId = UserContext.getUserId();
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("Connection", "keep-alive");
        response.setHeader("X-Accel-Buffering", "no");

        ServletOutputStream out = response.getOutputStream();
        CountDownLatch finished = new CountDownLatch(1);

        // 显式 subscribe + dispose：客户端断开时（写出失败 → onError）会取消上游订阅，
        // 从而触发 AgentService.stream 里的 doFinally（落库半截答案 + 释放 session 信号量）。
        // 原来的 toIterable () 阻塞迭代在写出异常时不会取消订阅，doFinally 收不到 CANCEL。
        Flux<String> stream;
        try {
            stream = agentService.stream(request.getQuery(), request.getSessionId(), userId);
        } catch (Exception e) {
            log.warn("Agent stream init failed: {}", e.getMessage());
            writeSseQuietly(out, "data: " + sseContent("[错误] " + streamErrorMessage(e)) + "\n\n");
            writeSseQuietly(out, "data: {\"done\": true}\n\n");
            return;
        }

        Disposable subscription = stream
                .doFinally(sig -> finished.countDown())
                .subscribe(
                        chunk -> writeSse(out, "data: " + sseContent(chunk) + "\n\n"),
                        err -> {
                            if (err instanceof UncheckedIOException) {
                                // 客户端断开导致的写失败，属正常，静默
                            } else {
                                log.error("Agent stream failed", err);
                                writeSseQuietly(out, "data: " + sseContent("[错误] " + streamErrorMessage(err)) + "\n\n");
                                writeSseQuietly(out, "data: {\"done\": true}\n\n");
                            }
                        },
                        () -> writeSseQuietly(out, "data: {\"done\": true}\n\n"));

        try {
            finished.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            // 正常结束/出错时订阅已终止，dispose 是空操作；若线程被中断提前退出，则主动取消订阅
            subscription.dispose();
        }
    }

    /** 写 SSE 数据；写出失败抛 UncheckedIOException，作为 onError 触发上游取消。 */
    private void writeSse(ServletOutputStream out, String data) {
        try {
            out.write(data.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 写 SSE 数据；失败静默（用于 done/错误标记，客户端已断开时无需处理）。 */
    private void writeSseQuietly(ServletOutputStream out, String data) {
        try {
            out.write(data.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // 连接已断开，忽略
        }
    }

    @Operation(summary = "获取对话历史")
    @GetMapping("/history/{sessionId}")
    public Result<List<ChatMessage>> history(@PathVariable String sessionId) {
        return Result.ok(agentService.history(sessionId, UserContext.getUserId()));
    }

    @Operation(summary = "清空对话历史")
    @DeleteMapping("/history/{sessionId}")
    public Result<Void> clearHistory(@PathVariable String sessionId) {
        agentService.clearHistory(sessionId, UserContext.getUserId());
        return Result.ok();
    }

    private String sseContent(String chunk) {
        return JSONUtil.toJsonStr(Map.of("content", chunk));
    }

    private String streamErrorMessage(Throwable error) {
        if (error instanceof BusinessException && error.getMessage() != null && !error.getMessage().isBlank()) {
            return error.getMessage();
        }
        return "AI 服务暂时不可用，请稍后重试";
    }
}
