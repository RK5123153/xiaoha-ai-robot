package com.quanxiaoha.xiaohaairobot.support;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicWebSearchResult;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SseChatSupport} 的单元测试 —— 钉住「先收尾、再落库」的顺序,以及「厂商挂起时自动重试」。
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

        SseChatSupport.pump(() -> Flux.just(chunk("你好")), 1, emitter,
                answer -> events.add("archive"), null);

        assertEquals(List.of("send", "complete", "archive"), events,
                "归档必须在流收尾之后 —— 前端不该等数据库");
    }

    @Test
    @DisplayName("出错:先补 error 事件再 complete,最后才落库")
    void completesBeforePersistingOnError() {
        List<String> events = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events);

        SseChatSupport.pump(() -> Flux.error(new IllegalStateException("上游挂了")), 1, emitter,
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
        SseChatSupport.pump(() -> Flux.just(chunk("")), 1, emitter,
                null, (reason, attempts) -> events.add("archive"));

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
        SseChatSupport.pump(() -> Flux.just(chunk("你好")), 1, emitter,
                answer -> events.add("archive"), null);

        assertTrue(events.contains("archive"), "模型答完了就该归档:" + events);
    }

    @Test
    @DisplayName("联网搜索的来源 → 正文之后补一个 event: source")
    void emitsSourceEvent() {
        List<String> sent = new ArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(new CopyOnWriteArrayList<>(), sent);

        Flux<ChatResponse> flux = Flux.just(chunk("回答"), sourceChunk());

        SseChatSupport.pump(() -> flux, 1, emitter, answer -> { }, null);

        // ⚠️ Spring 7 把「event:xxx」和「data:...」分成两条 DataWithMediaType,
        //    所以要把发出去的原始内容拼起来看
        String all = String.join("", sent);
        assertTrue(all.contains("event:source"), "该有 source 事件:" + all);
        assertTrue(all.contains("\"url\":\"https://lol.qq.com/news/1\""), all);
        assertTrue(all.contains("\"title\":\"腾讯电竞\""), all);
    }

    @Test
    @DisplayName("客户端断开(写 socket 失败)→ 正常收尾,不当成服务端故障")
    void completesNormallyWhenClientGone() {
        List<String> events = new CopyOnWriteArrayList<>();
        DisconnectingEmitter emitter = new DisconnectingEmitter(events);

        SseChatSupport.pump(() -> Flux.just(chunk("你好")), 1, emitter,
                answer -> events.add("archive"), null);

        assertTrue(events.contains("complete"), "要以「正常收尾」结束:" + events);
        // ⚠️ completeWithError 会让 Spring 走异步错误分支 → 日志里一条 ERROR + 一整坨栈
        //    (客户端断开是常事,不是服务端故障)
        assertFalse(events.contains("completeWithError"),
                "客户端断开不该被当成服务端故障:" + events);
        // 断开了也照样归档:模型答完了,答案该在就在(用户刷新页面能看到)
        assertTrue(events.contains("archive"), "模型答完了就该归档:" + events);
    }

    @Test
    @DisplayName("整条流超时 → 先补一个 error 事件再收尾")
    void emitsErrorEventOnTimeout() {
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> sent = new ArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events, sent);

        // 永远不结束的流 —— 模拟「模型一直没答完」
        SseChatSupport.pump(() -> Flux.never(), 1, emitter, answer -> { }, null);

        emitter.fireTimeout();

        String all = String.join("", sent);
        assertTrue(all.contains("event:error"), "超时要告诉前端原因:" + all);
        assertTrue(all.contains("超时"), all);
        assertTrue(events.contains("complete"), "补完 error 事件要收尾:" + events);
    }

    @Test
    @DisplayName("厂商挂起这一轮(pause_turn)而且没吐正文 → 自动重发一次,用户照样拿到答案")
    void retriesWhenTurnPaused() {
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> sent = new ArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events, sent);

        AtomicInteger calls = new AtomicInteger();
        List<String> answers = new CopyOnWriteArrayList<>();

        SseChatSupport.pump(() -> {
            // 第一次:厂商挂起这一轮(finishReason=pause_turn),一个字都没吐
            return (calls.incrementAndGet() == 1)
                    ? Flux.just(pausedChunk())
                    : Flux.just(chunk("今天的热点如下…"));
        }, 2, emitter, answers::add, (reason, attempts) -> events.add("empty"));

        assertEquals(2, calls.get(), "被挂起之后应该把同一个请求重发一遍");
        assertEquals(List.of("今天的热点如下…"), answers, "重试成功了就要把答案给出去");

        String all = String.join("", sent);
        assertTrue(all.contains("event:retry"), "重试前要告诉前端一声:" + all);
        // ⚠️ 重试成功了就不该再报错 —— 用户看到的应该是答案,不是一条警告
        assertFalse(all.contains("event:error"), "重试成功后不该再报错:" + all);
    }

    @Test
    @DisplayName("重试次数用完还是没正文 → 补 error 事件,并把试了几次说清楚")
    void givesUpAfterMaxAttempts() {
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> sent = new ArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events, sent);

        AtomicInteger calls = new AtomicInteger();

        SseChatSupport.pump(() -> {
            calls.incrementAndGet();
            return Flux.just(pausedChunk());
        }, 2, emitter, answer -> events.add("answer"), (reason, attempts) -> events.add("empty:" + reason + ":" + attempts));

        assertEquals(2, calls.get(), "最多试 2 次(配置值)");
        assertTrue(events.contains("empty:pause_turn:2"), "要把试了几次告诉落库这一层:" + events);

        String all = String.join("", sent);
        assertTrue(all.contains("event:error"), "没答出来总得告诉前端:" + all);
        assertTrue(all.contains("连续 2 次"), "要说清楚已经重试过:" + all);
    }

    @Test
    @DisplayName("没配重试(maxAttempts=1)→ 保持旧行为:一次就结束,不重发")
    void doesNotRetryWhenDisabled() {
        AtomicInteger calls = new AtomicInteger();
        List<String> events = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events, new ArrayList<>());

        SseChatSupport.pump(() -> {
            calls.incrementAndGet();
            return Flux.just(pausedChunk());
        }, 1, emitter, answer -> events.add("answer"), (reason, attempts) -> events.add("empty:" + attempts));

        assertEquals(1, calls.get(), "maxAttempts=1 就不该重发");
        assertTrue(events.contains("empty:1"), "一次就结束:" + events);
    }

    @Test
    @DisplayName("已经吐过正文再被挂起 → 不重试(重发会把那半截重复一遍)")
    void doesNotRetryWhenBodyAlreadyStarted() {
        AtomicInteger calls = new AtomicInteger();
        List<String> answers = new CopyOnWriteArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(new CopyOnWriteArrayList<>(), new ArrayList<>());

        SseChatSupport.pump(() -> {
            calls.incrementAndGet();
            // 先吐半句,再以 pause_turn 收场
            return Flux.just(chunk("今天的热点"), pausedChunk());
        }, 2, emitter, answers::add, (reason, attempts) -> { });

        assertEquals(1, calls.get(), "有正文就别重试了");
        assertEquals(List.of("今天的热点"), answers, "已有的半截当答案给出去");
    }

    @Test
    @DisplayName("不是 pause_turn 的空正文(比如 max_tokens)→ 不重试,原样报错")
    void doesNotRetryOnOtherFinishReasons() {
        AtomicInteger calls = new AtomicInteger();
        List<String> events = new CopyOnWriteArrayList<>();
        List<String> sent = new ArrayList<>();
        RecordingEmitter emitter = new RecordingEmitter(events, sent);

        SseChatSupport.pump(() -> {
            calls.incrementAndGet();
            return Flux.just(chunkWithFinishReason("max_tokens"));
        }, 3, emitter, answer -> events.add("answer"), (reason, attempts) -> events.add("empty"));

        assertEquals(1, calls.get(), "max_tokens 重发也没用 —— 预算不够,再发一次还是不够");
        assertTrue(events.contains("empty"), "该走「没正文」这条路:" + events);
        assertTrue(String.join("", sent).contains("max_tokens"), "错误提示要说清原因");
    }

    /** 造一个分片 */
    private static ChatResponse chunk(String text) {
        AssistantMessage message = AssistantMessage.builder()
                .content(text)
                .properties(Map.of())
                .build();
        return new ChatResponse(List.of(new Generation(message)));
    }

    /**
     * 造一个「厂商把这一轮挂起」的分片 —— 没有正文,结束原因是 {@code pause_turn}。
     *
     * <p>实测(MiniMax + Anthropic 兼容协议):联网搜索的结果已经拿到、模型正在组织答案时被打断,
     * 这一轮就以「没有正文 + pause_turn」收场。
     */
    private static ChatResponse pausedChunk() {
        return chunkWithFinishReason(ChatContentSupport.FINISH_REASON_PAUSE_TURN);
    }

    /** 造一个「没有正文、但带结束原因」的分片 */
    private static ChatResponse chunkWithFinishReason(String finishReason) {
        AssistantMessage message = AssistantMessage.builder()
                .content("")
                .properties(Map.of())
                .build();
        return new ChatResponse(List.of(new Generation(message,
                ChatGenerationMetadata.builder().finishReason(finishReason).build())));
    }

    /**
     * 造一个「带联网搜索来源」的 chunk —— 厂商把来源挂在<b>响应级</b>的 metadata 上,
     * 而且这个 chunk 没有正文(会被正文过滤器丢掉),所以后端必须在丢之前把它捞出来。
     */
    private static ChatResponse sourceChunk() {
        return new ChatResponse(List.of(), ChatResponseMetadata.builder()
                .keyValue("web-search-results", List.of(
                        new AnthropicWebSearchResult("腾讯电竞", "https://lol.qq.com/news/1", "2025/07/07")))
                .build());
    }

    /** 记事件顺序的 emitter(没绑 handler,send 会先进缓冲区,不会真的写响应) */
    private static final class RecordingEmitter extends SseEmitter {

        private final List<String> events;

        /** 发出去的原始内容(SSE 文本,形如 "event:source\ndata:[…]\n") */
        private final List<String> sent;

        /** 超时回调 —— 单元测试里没有容器,得自己点火 */
        private Runnable timeoutCallback;

        private RecordingEmitter(List<String> events) {
            this(events, new ArrayList<>());
        }

        private RecordingEmitter(List<String> events, List<String> sent) {
            this.events = events;
            this.sent = sent;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            // ⚠️ Spring 7 的 build() 返回 Set<DataWithMediaType>(原始 SSE 文本),
            //    不是能按名字取值的对象 —— 只能按文本断言
            for (ResponseBodyEmitter.DataWithMediaType item : builder.build()) {
                this.sent.add(String.valueOf(item.getData()));
            }
            super.send(builder);
            this.events.add("send");
        }

        @Override
        public void complete() {
            this.events.add("complete");
            super.complete();
        }

        @Override
        public void onTimeout(Runnable callback) {
            this.timeoutCallback = callback;
            super.onTimeout(callback);
        }

        /** 手动触发「整条流超时」 */
        void fireTimeout() {
            if (this.timeoutCallback == null) {
                throw new IllegalStateException("没有注册超时回调");
            }
            this.timeoutCallback.run();
        }
    }

    /** 模拟「客户端已经断开」:写 socket 直接抛 IOException */
    private static final class DisconnectingEmitter extends SseEmitter {

        private final List<String> events;

        private DisconnectingEmitter(List<String> events) {
            this.events = events;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            // 浏览器切走 / 关标签页 / 系统休眠,写出去时就是这种错
            throw new IOException("你的主机中的软件中止了一个已建立的连接。");
        }

        @Override
        public void complete() {
            this.events.add("complete");
            super.complete();
        }

        @Override
        public void completeWithError(Throwable ex) {
            this.events.add("completeWithError");
            super.completeWithError(ex);
        }
    }
}
