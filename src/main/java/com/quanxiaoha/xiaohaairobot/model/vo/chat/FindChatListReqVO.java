package com.quanxiaoha.xiaohaairobot.model.vo.chat;

import com.quanxiaoha.xiaohaairobot.model.common.BaseCursorQuery;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

/**
 * 查询历史对话列表 —— 入参(游标分页)。
 *
 * <p>用法:
 * <ul>
 *   <li><b>不带 cursor</b> → 最近更新的会话(侧边栏最上面那批);</li>
 *   <li><b>带上返回的 nextCursor</b> → 更早更新的会话,一直往下翻。</li>
 * </ul>
 *
 * <p>⚠️ <b>没有页码、没有搜索条件</b>:这一版只做「按更新时间倒序的列表」。
 * 要按标题搜历史会话的话,得在库里做模糊匹配(走不了索引),是另一个接口的事 ——
 * 别把这层做成「万能查询参数」,那会让索引失效、SQL 变得没法优化。
 */
@Data
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class FindChatListReqVO extends BaseCursorQuery {
}
