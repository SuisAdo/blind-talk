package dev.blindtalk;

import java.util.List;

/**
 * 训练与评测共用的一轮诊断计算，连接 Providers 的诊断校验与 FollowupPolicy 的追问选择。
 * 只返回计算结果；结果是否仍可接受、是否推进状态，由各自调用方的事务决定。
 */
public final class DiagnosisRound {
  public record Result(Providers.Diagnosis diagnosis,FollowupPolicy.Decision routing) {}
  public static Result run(Providers providers,String owner,String job,Catalog.Question question,String promptId,
      String prompt,String reference,String answer,List<String> history,FollowupPolicy.Context guidance,String kind) throws Exception {
    var diagnosis=providers.diagnose(owner,job,question,promptId,prompt,reference,answer,history,guidance);
    Providers.validate(question,answer,diagnosis);
    return new Result(diagnosis,FollowupPolicy.select(question,kind,diagnosis,guidance));
  }
  private DiagnosisRound() {}
}
