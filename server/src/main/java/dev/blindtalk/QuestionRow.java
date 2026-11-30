package dev.blindtalk;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 题目表的持久化映射对象，对应题目版本标识、标题、分类和完整题目内容。
 * 由 QuestionMapper 读写，再由 Catalog 转换成训练使用的题目结构。
 */
@TableName("question")
public class QuestionRow {
  @TableId private String id;
  private String title;
  private String category;
  private String payload;

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getTitle() {
    return title;
  }

  public void setTitle(String title) {
    this.title = title;
  }

  public String getCategory() {
    return category;
  }

  public void setCategory(String category) {
    this.category = category;
  }

  public String getPayload() {
    return payload;
  }

  public void setPayload(String payload) {
    this.payload = payload;
  }
}
