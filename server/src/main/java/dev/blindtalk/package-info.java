/**
 * 盲讲训练场后端：训练主链路与本机复核、评测工具共处一个包，按业务职责协作。
 *
 * <p>训练先读 {@link dev.blindtalk.Api}、{@link dev.blindtalk.Training} 和
 * {@link dev.blindtalk.Worker}，再沿诊断、调用保护和进度推送继续。
 * 质量旁路先读 {@link dev.blindtalk.Feedback}、{@link dev.blindtalk.DatasetPublisher}
 * 和 {@link dev.blindtalk.EvaluationLedger}；共用诊断计算，不推进用户训练轮次。
 *
 * <p>逐文件职责、配置、测试及正常/异常/恢复阅读顺序见 server/README.md。
 */
package dev.blindtalk;
