package dev.blindtalk;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 复核、样本清单和评测报告的私有本地文件边界。
 * 限制导入导出路径，校验已有不可变内容；文件用于交换和导出，不能替代数据库恢复事实。
 */
@Component
public class QualityFiles {
  private final Path root;
  public QualityFiles(@Value("${blind.quality-dir:.data/quality}") String root){this.root=Path.of(root).toAbsolutePath().normalize();}
  public Path path(String relative) throws IOException {
    if(relative==null||Path.of(relative).isAbsolute())throw new IOException("只允许质量目录内的相对路径");
    Path target=root.resolve(relative).normalize();
    if(!target.startsWith(root)||target.equals(root))throw new IOException("路径越界");
    for(Path p=target;p!=null;p=p.getParent()) {
      if(Files.isSymbolicLink(p))throw new IOException("质量文件路径不能经过符号链接");
    }
    return target;
  }
  public byte[] read(String relative) throws IOException {
    Path target=path(relative);
    if(Files.size(target)>10_000_000)throw new IOException("质量文件过大");
    return Files.readAllBytes(target);
  }
  public Path immutable(String relative,byte[] bytes) throws IOException {
    if(bytes.length>10_000_000)throw new IOException("质量文件过大，请分批导出");
    Path target=path(relative);Files.createDirectories(target.getParent());
    if(Files.exists(target)) {if(!Arrays.equals(read(relative),bytes))throw new IOException("既有产物与冻结内容不一致，拒绝覆盖");return target;}
    Path temporary=Files.createTempFile(target.getParent(),"pending-",".tmp");
    try {
      try(var file=FileChannel.open(temporary,StandardOpenOption.WRITE)) {
        var buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining())file.write(buffer);file.force(true);
      }
      Files.move(temporary,target,StandardCopyOption.ATOMIC_MOVE);
      if(!Arrays.equals(read(relative),bytes))throw new IOException("导出校验失败");
      return target;
    }finally{Files.deleteIfExists(temporary);}
  }
}
