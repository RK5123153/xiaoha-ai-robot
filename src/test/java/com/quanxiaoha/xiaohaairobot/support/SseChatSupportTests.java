package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SseChatSupport} 的单元测试 —— 钉住「先收尾、再落库」的顺序。
 *
 * <p>为什么这个顺序重要:落库(写 Cassandra 记忆 + PostgreSQL 归档)是阻塞的数据库操作,
 * 放在 {@code emitter.complete()} 之前的话,浏览器要等两次写库完成才知道「这轮结束了」——
 * 数据库慢就白等,数据库卡住 SSE 连接就一直吊着(直到 5 分钟超时)。
 */
class SseChatSupportTests {

    @Test
    @DisplayName("正常结束:先 complete,再回调落库")
    void completesBeforePersisting() {
        List<String> events = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events);

        SseChatSupport.pump(Flux.just(chunk("你好")), emitter,
                answer -> events.add("archive"), null);

        assertEquals(List.of("send", "complete", "archive"), events,
                "归档必须在流收尾之后 —— 前端不该等数据库");
    }

    @Test
    @DisplayName("出错:先补 error 事件再 complete,最后才落库")
    void completesBeforePersistingOnError() {
        List<String> events = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events);

        SseChatSupport.pump(Flux.error(new IllegalStateException("上游挂了")), emitter,
                null, null, error -> events.add("archive"));

        assertEquals(List.of("send", "complete", "archive"), events,
                "出错时也一样:先把错误告诉前端,再落库");
    }

    @Test
    @DisplayName("没有正文:先补 error 事件再 complete,最后才落库")
    void completesBeforePersistingOnEmptyAnswer() {
        List<String> events = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events);

        // 空分片 = 模型压根没吐出正文
        SseChatSupport.pump(Flux.just(chunk("")), emitter,
                null, reason -> events.add("archive"));

        assertEquals(List.of("send", "complete", "archive"), events);
    }

    @Test
    @DisplayName("客户端中途断开 → 后续分片不再抛异常,这一轮照样按「完成」归档")
    void ignoresSendAfterClientGone() {
        List<String> events = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events);
        // 模拟客户端断开:emitter 已经收尾,再 send 会抛 IllegalStateException
        emitter.complete();

        // 不能抛出去:冒到 reactor 会被当成「流失败」,这一轮就被记成「出错」了
        SseChatSupport.pump(Flux.just(chunk("你好")), emitter,
                answer -> events.add("archive"), null);

        assertTrue(events.contains("archive"), "模型答完了就该归档:" + events);
    }

    /** 造一个分片 */
    private static ChatResponse chunk(String text) {
        AssistantMessage message = AssistantMessage.builder()
                .content(text)
                .properties(Map.of())
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    /** 记事件顺序的 emitter(没绑 handler,send 会先进缓冲区,不会真的写响应) */
    private static final class RecordingEmitter extends SseEmitter {

        private final List<String> events;

        private RecordingEmitter(List<String> events) {
            this.events = events;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            // 先发再记:发不出去(客户端已断开)就不该记成「发过了」
            super.send(builder);
            this.events.add("send");
        }

        @Override
        public void complete() {
            this.events.add("complete");
            super.complete();
        }
    }
}
