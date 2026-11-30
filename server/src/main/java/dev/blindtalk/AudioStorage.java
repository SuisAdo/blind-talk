package dev.blindtalk;

import io.minio.*;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 单轮录音的存储与生命周期入口，连接上传、私有回听和后台转写。
 * 按每条录音的元数据选择本地或 MinIO，管理幂等上传、转码和未引用文件清理。
 */
@Service
public class AudioStorage {
  @org.springframework.beans.factory.annotation.Value("${blind.maintenance-mode:false}")
  private boolean maintenance;
  private final JdbcTemplate db;
  private final Training training;
  private final Path directory;
  private final String storage, bucket, ffmpeg;
  private final MinioClient minio;
  private final TransactionTemplate tx;

  public AudioStorage(
      JdbcTemplate db, TransactionTemplate tx,
      Training training,
      @Value("${blind.storage}") String storage,
      @Value("${blind.storage-dir}") String directory,
      @Value("${blind.minio-url}") String url,
      @Value("${blind.minio-user}") String user,
      @Value("${blind.minio-password}") String password,
      @Value("${blind.minio-bucket}") String bucket,
      @Value("${blind.ffmpeg}") String ffmpeg) {
    this.db = db;
    this.tx = tx;
    this.training = training;
    this.storage = storage;
    this.directory = Path.of(directory).toAbsolutePath().normalize();
    this.bucket = bucket;
    this.ffmpeg = ffmpeg;
    this.minio = MinioClient.builder().endpoint(url).credentials(user, password)
        .httpClient(new okhttp3.OkHttpClient.Builder().callTimeout(45,TimeUnit.SECONDS).build()).build();
  }

  public Map<String, String> upload(String user, MultipartFile file) throws Exception {
    return upload(user,file,Support.id());
  }

  public Map<String, String> upload(String user, MultipartFile file, String request) throws Exception {
    String type = file.getContentType() == null ? "" : file.getContentType().split(";")[0];
    if (file.isEmpty()
        || file.getSize() > 20L * 1024 * 1024
        || !Set.of("audio/webm", "audio/ogg", "audio/wav", "audio/x-wav", "audio/mpeg", "audio/mp4")
            .contains(type)) throw Support.bad("仅支持 20MB 内的音频文件");
    if(request==null||!request.matches("[A-Za-z0-9_-]{8,80}"))throw Support.bad("上传请求 ID 无效");
    String hash;
    try(var in=file.getInputStream()) {
      var digest=java.security.MessageDigest.getInstance("SHA-256");
      byte[] buffer=new byte[8192]; int n;
      while((n=in.read(buffer))!=-1)digest.update(buffer,0,n);
      hash=java.util.HexFormat.of().formatHex(digest.digest());
    }
    String candidate=Support.id();
    try {
      db.update("INSERT INTO audio_file(id,user_id,object_key,content_type,size_bytes,created_at,storage_backend,bucket_name,upload_state,upload_request,content_hash) VALUES(?,?,?,?,?,?,?,?,'PENDING',?,?)",
          candidate,user,user+"/"+candidate,type,file.getSize(),System.currentTimeMillis(),storage,bucket,request,hash);
    } catch(org.springframework.dao.DuplicateKeyException ignored) {}
    var row=db.queryForMap("SELECT * FROM audio_file WHERE user_id=? AND upload_request=?",user,request);
    if(!hash.equals(row.get("content_hash"))||!type.equals(row.get("content_type")))throw Support.conflict("上传请求 ID 已用于不同内容");
    String id=(String)row.get("id"),key=(String)row.get("object_key"), backend=(String)row.get("storage_backend"),storedBucket=(String)row.get("bucket_name");
    if("READY".equals(row.get("upload_state")))return Map.of("id",id);
    String token=Support.id();long now=System.currentTimeMillis();
    if(db.update("UPDATE audio_file SET upload_state='UPLOADING',upload_token=?,upload_until=? WHERE id=? AND (upload_state='PENDING' OR (upload_state='UPLOADING' AND upload_until<?))",token,now+3600000,id,now)!=1)
      throw Support.conflict("录音正在上传或已过期，请稍后重试或重新录音");
    try (InputStream input = file.getInputStream()) {
      if ("local".equals(backend)) {
        Path target = directory.resolve(key);
        Files.createDirectories(target.getParent());
        Files.copy(input, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } else {
        if (!minio.bucketExists(BucketExistsArgs.builder().bucket(storedBucket).build())) {
          try {
            minio.makeBucket(MakeBucketArgs.builder().bucket(storedBucket).build());
          } catch (io.minio.errors.ErrorResponseException e) {
            if (!minio.bucketExists(BucketExistsArgs.builder().bucket(storedBucket).build())) throw e;
          }
        }
        minio.putObject(
            PutObjectArgs.builder().bucket(storedBucket).object(key).stream(input, file.getSize(), -1)
                .contentType(type)
                .build());
      }
    } catch (Exception e) {
      db.update("UPDATE audio_file SET upload_state='PENDING',upload_token=NULL,upload_until=0 WHERE id=? AND upload_token=?",id,token);
      throw e;
    }
    if(db.update("UPDATE audio_file SET upload_state='READY',upload_token=NULL,upload_until=0 WHERE id=? AND upload_state='UPLOADING' AND upload_token=?",id,token)!=1)
      throw Support.conflict("上传状态已变化，请重新查询");
    return Map.of("id", id);
  }

  private void remove(String key) throws Exception {
    if ("local".equals(storage)) Files.deleteIfExists(directory.resolve(key));
    else minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
  }

  public InputStream open(String user, String id) throws Exception {
    var row=training.owned("audio_file", id, user);
    if(!"READY".equals(row.get("upload_state")))throw Support.conflict("录音尚不可用");
    String key=(String)row.get("object_key");
    if ("local".equals(row.get("storage_backend"))) return Files.newInputStream(directory.resolve(key));
    return minio.getObject(GetObjectArgs.builder().bucket((String)row.get("bucket_name")).object(key).build());
  }

  @Scheduled(fixedDelay=60000)
  public void cleanup() {
    if(maintenance)return;
    long now=System.currentTimeMillis();
    for(var row:db.queryForList("SELECT * FROM audio_file WHERE created_at<? AND upload_until<? AND upload_state<>'DELETED' AND NOT EXISTS (SELECT 1 FROM training_turn t WHERE t.audio_id=audio_file.id) ORDER BY created_at LIMIT 50",now-86400000,now)) {
      String id=(String)row.get("id");
      boolean claimed=Boolean.TRUE.equals(tx.execute(status->{
        var live=db.queryForMap("SELECT * FROM audio_file WHERE id=? FOR UPDATE",id);
        if("DELETED".equals(live.get("upload_state"))||((Number)live.get("upload_until")).longValue()>System.currentTimeMillis()
            ||!db.queryForList("SELECT id FROM training_turn WHERE audio_id=?",id).isEmpty())return false;
        db.update("UPDATE audio_file SET upload_state='CLEANING' WHERE id=?",id);return true;
      }));
      if(!claimed)continue;
      try {
        String key=(String)row.get("object_key");
        if("local".equals(row.get("storage_backend")))Files.deleteIfExists(directory.resolve(key));
        else minio.removeObject(RemoveObjectArgs.builder().bucket((String)row.get("bucket_name")).object(key).build());
        db.update("UPDATE audio_file SET upload_state='DELETED' WHERE id=? AND upload_state='CLEANING'",id);
      }catch(Exception e){org.slf4j.LoggerFactory.getLogger(AudioStorage.class).warn("audio_cleanup_pending id={} type={}",id,e.getClass().getSimpleName());}
    }
  }

  public Path wav(String user, String id, Path workspace) throws Exception {
    return wav(user,id,workspace,null);
  }

  String evaluationTranscodeIdentity() { return Support.hash(ffmpeg); }

  Path wav(String user, String id, Path workspace, String expectedHash) throws Exception {
    Path source = workspace.resolve("input"),
        target = workspace.resolve("answer.wav"),
        log = workspace.resolve("ffmpeg.log");
    try (var input = open(user, id)) {
      Files.copy(input, source);
    }
    if (expectedHash != null) {
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      try (var data = new java.security.DigestInputStream(Files.newInputStream(source),digest)) {
        data.transferTo(java.io.OutputStream.nullOutputStream());
      }
      if (!expectedHash.equals(java.util.HexFormat.of().formatHex(digest.digest())))
        throw Support.conflict("本次读取的录音与冻结哈希不一致");
    }
    Process process =
        new ProcessBuilder(
                ffmpeg,
                "-nostdin",
                "-v",
                "error",
                "-y",
                "-i",
                source.toString(),
                "-vn",
                "-ac",
                "1",
                "-ar",
                "16000",
                "-t",
                "300",
                target.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
    try {
      if (!process.waitFor(25, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        process.waitFor();
        throw new Providers.PermanentFailure("音频转码超时");
      }
      if (process.exitValue() != 0 || !Files.exists(target))
        throw new Providers.PermanentFailure("音频无法解码，请重新录音");
      // Refuse oversized recordings instead of silently accepting a truncated answer.
      if (Files.size(target) >= 300L * 16000 * 2)
        throw new Providers.PermanentFailure("每轮录音请控制在 5 分钟以内");
      return target;
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }
}
