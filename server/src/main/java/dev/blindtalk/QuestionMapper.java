package dev.blindtalk;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 题目表的 MyBatis-Plus 数据访问接口，供 Catalog 加载和查询版本化题目。
 * 训练状态、作业与评测事务由各业务服务管理，不由这个 Mapper 推进。
 */
@Mapper
public interface QuestionMapper extends BaseMapper<QuestionRow> {}
