package dev.blindtalk;

import java.util.ArrayList;
import java.util.List;

/**
 * 原始录音转写旁的疑似术语提示，为诊断和追问提供解释候选。
 * 当前词表范围有限；不替换原转写，偏移和逐字引文始终对应原文。
 */
public final class TranscriptHints {
  public record Hint(int start, int end, String original, String candidate, String reason) {}
  public record Result(String version, List<Hint> hints) {}

  public static Result forAudio(Catalog.Question question, String raw) {
    var hints = new ArrayList<Hint>();
    if ("volatile-v1".equals(question.id()) && raw != null
        && !raw.matches("(?s).*(?:类名|地名|名为|叫作|叫做|名字).*")) {
      for (int index = raw.indexOf("县程"); index >= 0; index = raw.indexOf("县程", index + 2)) {
        hints.add(new Hint(index, index + 2, "县程", "线程", "当前并发题中的疑似技术术语同音误识，尚未经用户确认"));
      }
    }
    return new Result("terminology-v1", List.copyOf(hints));
  }

  public static Result none() { return new Result("terminology-v1", List.of()); }
  private TranscriptHints() {}
}
