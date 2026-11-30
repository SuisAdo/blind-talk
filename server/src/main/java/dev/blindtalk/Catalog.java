package dev.blindtalk;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import java.util.List;
import java.util.Map;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 版本化题库入口，启动时加载题目，向训练和评测提供参考解释、考查点及候选追问。
 * 通过 QuestionMapper 访问题目表；复练当前支持的考查点及变式也在这里定义。
 */
@Service
public class Catalog implements ApplicationRunner {
  public record Probe(String id, String prompt, String reference) {}

  public record ReviewCheckpoint(String id, String label, String sourcePromptId, Probe variant) {}

  private static final Map<String, ReviewCheckpoint> REVIEW_CHECKPOINTS =
      Map.of(
          "volatile-v1",
          new ReviewCheckpoint(
              "visibility-vs-atomicity",
              "可见性与原子性",
              "main",
              new Probe(
                  "review-stock-v1",
                  "秒杀只剩一件库存。两个请求先判断有库存再各自扣减。把库存字段设为 volatile 能防止超卖吗？请说明哪些步骤必须一起完成。",
                  "volatile 只能让库存变化可见。两个请求仍可能都通过检查，检查库存和扣减必须原子完成，可用锁或带条件的数据库更新。")));

  public static ReviewCheckpoint reviewCheckpoint(String questionId) {
    return REVIEW_CHECKPOINTS.get(questionId);
  }

  public record Question(
      String id,
      String title,
      String category,
      List<String> checkpoints,
      String reference,
      List<String> mistakes,
      List<Probe> probes,
      Probe transfer) {}

  private final QuestionMapper mapper;

  public Catalog(QuestionMapper mapper) {
    this.mapper = mapper;
  }

  @Override
  public void run(ApplicationArguments args) throws Exception {
    try (var input = new ClassPathResource("questions.json").getInputStream()) {
      for (Question question : Support.JSON.readValue(input, Question[].class)) {
        if (mapper.selectById(question.id()) != null) continue;
        QuestionRow row = new QuestionRow();
        row.setId(question.id());
        row.setTitle(question.title());
        row.setCategory(question.category());
        row.setPayload(Support.json(question));
        try {
          mapper.insert(row);
        } catch (DuplicateKeyException ignored) {
          /* Another instance seeded it. */
        }
      }
    }
  }

  public List<Map<String, String>> list() {
    return mapper.selectList(new QueryWrapper<QuestionRow>().orderByAsc("id")).stream()
        .map(row ->
            Map.of("id", row.getId(), "title", row.getTitle(), "category", row.getCategory()))
        .toList();
  }

  public Question get(String id) {
    QuestionRow row = mapper.selectById(id);
    if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "题目不存在");
    return Support.read(row.getPayload(), Question.class);
  }
}
