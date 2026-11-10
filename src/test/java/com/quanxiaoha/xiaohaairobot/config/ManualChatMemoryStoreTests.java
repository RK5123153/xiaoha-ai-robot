package com.quanxiaoha.xiaohaairobot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ManualChatMemoryStore} 的单元测试 —— <b>不起 Spring 上下文,不烧 token</b>。
 *
 * <p>这个类纯粹是内存里的数据结构,直接 new 出来测就行,
 * 重点覆盖教程版代码里最容易出问题、而肉眼看不出来的地方:
 * 消息顺序、副本隔离、滑动窗口、LRU 淘汰。
 */
class ManualChatMemoryStoreTests {

    @Test
    @DisplayName("一轮对话按「用户提问 → 助手回复」的顺序入库")
    void appendTurnKeepsOrder() {
        ManualChatMemoryStore store = new ManualChatMemoryStore(10, 50);

        store.appendTurn("c1", "你是谁", "我是小哈");
        store.appendTurn("c1", "你会什么", "我会写 Java");

        List<Message> history = store.history("c1");
        assertEquals(4, history.size());
        assertEquals("你是谁", history.get(0).getText());
        assertEquals("我是小哈", history.get(1).getText());
        assertEquals("你会什么", history.get(2).getText());
        assertEquals("我会写 Java", history.get(3).getText());
        // 角色也要对:user / assistant 交替
        assertEquals("user", history.get(0).getMessageType().getValue());
        assertEquals("assistant", history.get(1).getMessageType().getValue());
    }

    @Test
    @DisplayName("history 返回的是副本,外部改不动仓库里的数据")
    void historyReturnsCopy() {
        ManualChatMemoryStore store = new ManualChatMemoryStore(10, 50);
        store.appendTurn("c1", "你好", "你好呀");

        List<Message> history = store.history("c1");
        // 不可变副本:调用方想往里塞东西会直接抛异常,不会污染仓库
        assertThrows(UnsupportedOperationException.class,
                () -> history.add(new org.springframework.ai.chat.messages.UserMessage("偷偷加一条")));
        assertEquals(2, store.history("c1").size());
    }

    @Test
    @DisplayName("滑动窗口:超过上限时丢掉最老的消息")
    void windowTrimsOldestMessages() {
        // 上限 4 条 = 2 轮
        ManualChatMemoryStore store = new ManualChatMemoryStore(10, 4);

        store.appendTurn("c1", "u1", "a1");
        store.appendTurn("c1", "u2", "a2");
        store.appendTurn("c1", "u3", "a3");

        List<Message> history = store.history("c1");
        assertEquals(4, history.size());
        // 最老的一轮(u1/a1)被挤掉,留下最近两轮
        assertEquals("u2", history.get(0).getText());
        assertEquals("a2", history.get(1).getText());
        assertEquals("u3", history.get(2).getText());
        assertEquals("a3", history.get(3).getText());
    }

    @Test
    @DisplayName("会话数超过上限时,最久没访问的会被 LRU 淘汰")
    void lruEvictsOldestConversation() {
        // 最多留 2 个会话
        ManualChatMemoryStore store = new ManualChatMemoryStore(2, 50);

        store.appendTurn("A", "u1", "a1");
        store.appendTurn("B", "u2", "a2");
        store.appendTurn("C", "u3", "a3"); // 触发淘汰

        assertEquals(2, store.conversationCount());
        assertTrue(store.history("A").isEmpty(), "最久没访问的 A 应该被淘汰");
        assertFalse(store.history("B").isEmpty());
        assertFalse(store.history("C").isEmpty());
    }

    @Test
    @DisplayName("clear 能清掉会话,重复清返回 false")
    void clearRemovesConversation() {
        ManualChatMemoryStore store = new ManualChatMemoryStore(10, 50);
        store.appendTurn("c1", "你好", "你好呀");

        assertTrue(store.clear("c1"));
        assertFalse(store.clear("c1"), "第二次 clear 应该返回 false");
        assertTrue(store.history("c1").isEmpty());
        assertEquals(0, store.conversationCount());
    }

    @Test
    @DisplayName("概览:消息条数 / 轮数 / 会话数")
    void snapshotsReportCounts() {
        ManualChatMemoryStore store = new ManualChatMemoryStore(10, 50);
        store.appendTurn("c1", "u1", "a1");
        store.appendTurn("c1", "u2", "a2");

        List<ManualChatMemoryStore.Snapshot> snapshots = store.snapshots();
        assertEquals(1, snapshots.size());
        assertEquals("c1", snapshots.get(0).chatId());
        assertEquals(4, snapshots.get(0).messageCount());
        assertEquals(2, snapshots.get(0).turnCount());
        assertEquals(1, store.conversationCount());
    }
}
