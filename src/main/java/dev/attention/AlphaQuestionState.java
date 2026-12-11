package dev.attention;

import java.sql.SQLException;

/** 固定问答取证视图的存储边界，输入来自已校验且持久入账的前台任务。 */
@FunctionalInterface
interface AlphaQuestionState {
  /** 固定问题的已登记事实与可选发布代。 */
  AlphaQuestion.Input freeze(AlphaForegroundStore.Task task) throws SQLException;
}
