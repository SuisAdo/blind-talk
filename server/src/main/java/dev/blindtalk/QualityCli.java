package dev.blindtalk;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 本机人工复核与样本发布的维护命令入口，连接 QualityReview、DatasetPublisher 和 QualityFiles。
 * 负责导出待复核项、导入声明、发布及恢复；不开放公共管理接口，也不调用模型生成标签。
 */
@Component
@Order(200)
public class QualityCli implements ApplicationRunner {
  public record Publication(String datasetId,String version,String publisherAlias,List<DatasetPublisher.Source> cases) {}
  private final QualityReview reviews;
  private final DatasetPublisher datasets;
  private final QualityFiles files;
  private final String command,owner,file,reviewer,release;
  public QualityCli(QualityReview reviews,DatasetPublisher datasets,QualityFiles files,
      @Value("${blind.quality-command:}") String command,@Value("${blind.quality-owner:}") String owner,
      @Value("${blind.quality-file:review-queue.json}") String file,@Value("${blind.quality-reviewer:}") String reviewer,
      @Value("${blind.quality-release:}") String release) {
    this.reviews=reviews;this.datasets=datasets;this.files=files;this.command=command;this.owner=owner;this.file=file;this.reviewer=reviewer;this.release=release;
  }
  @Override public void run(ApplicationArguments args) throws Exception {
    if(command.isBlank())return;
    QualityReview.required(owner,36,"必须指定已有用户的 quality-owner");
    Object result;
    switch(command) {
      case "export-feedback" -> {
        var queue=reviews.exportQueue(owner);
        files.immutable(file,Feedback.canonical(Map.of("schemaVersion","quality-review-packet-v1","ownerId",owner,"items",queue)).getBytes(StandardCharsets.UTF_8));
        result=Map.of("file",file,"exported",queue.size(),"limit",100);
      }
      case "import-reviews" -> {
        var inputs=Support.read(new String(files.read(file),StandardCharsets.UTF_8),QualityReview.Input[].class);
        if(inputs.length==0||inputs.length>100)throw Support.bad("每批导入 1–100 个复核");
        var rows=new ArrayList<Object>();boolean failed=false;
        for(var in:inputs) {
          try {rows.add(reviews.review(owner,reviewer,in));}
          catch(RuntimeException e){failed=true;rows.add(Map.of("feedbackId",in==null?"":Objects.toString(in.feedbackId(),""),"error",Objects.toString(e.getMessage(),e.getClass().getSimpleName())));}
        }
        String report="reviews/import-"+Support.id()+".json";
        files.immutable(report,Feedback.canonical(rows).getBytes(StandardCharsets.UTF_8));
        System.out.println("Quality import report: "+report);
        if(failed)throw Support.conflict("部分复核未导入，请查看报告；原请求可幂等重放");
        result=Map.of("imported",rows.size(),"report",report);
      }
      case "publish" -> {
        var plan=Support.read(new String(files.read(file),StandardCharsets.UTF_8),Publication.class);
        var prepared=datasets.prepare(owner,plan.datasetId(),plan.version(),plan.cases(),plan.publisherAlias());
        result=datasets.publish(owner,(String)prepared.get("releaseId"));
      }
      case "resume" -> result=datasets.publish(owner,release);
      case "verify" -> {
        var manifest=datasets.readPublished(owner,release);
        result=Map.of("releaseId",release,"verified",true,"caseCount",manifest.path("cases").size());
      }
      case "withdrawals" -> result=datasets.exportWithdrawals(owner,release);
      default -> throw Support.bad("未知 quality-command");
    }
    System.out.println("Quality result: "+Feedback.canonical(result));
  }
}
