package com.quanxiaoha.xiaohaairobot.support;

/**
 * 一轮对话的落库目标(端口)—— 记忆(Cassandra)、归档(PostgreSQL)各一个实现。
 *
 * <p><b>为什么抽成端口</b>:「这一轮要写进哪些地方」应该是一件<b>装配</b>的事,
 * 而不是散在业务代码里的 if 语句。抽成端口之后:
 * <ul>
 *   <li>「记忆只收成功的轮次、归档三种结局都收」这条规则,变成各个目标自己的判断,
 *       而不是调用方要记住的约定;</li>
 *   <li>加第三个落库目标(统计、审计、向量库……)只要多一个实现类,业务代码一行不用改;</li>
 *   <li>某个目标挂了不会连累别的目标(见 {@code ChatTurnRecorder})。</li>
 * </ul>
 */
public interface TurnStore {

    /**
     * 存一轮对话。
     *
     * <p>实现方自己决定收不收这一轮(比如记忆只收成功的轮次)。
     *
     * @param turn 这一轮的事实
     */
    void store(TurnRecord turn);
}
