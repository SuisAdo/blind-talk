package dev.blindtalk;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 账号与访问令牌服务，为 Api 和 SSE 确定当前用户。
 * 提供注册、密码校验和令牌验证；具体资源归属仍由各业务服务核对。
 */
@Service
public class Auth {
  private final JdbcTemplate db;
  private final ReadCache readCache;
  private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

  public Auth(JdbcTemplate db, ReadCache readCache) {
    this.db = db;
    this.readCache = readCache;
  }

  public Map<String, String> register(String name, String password) {
    if (name == null
        || !name.matches("[A-Za-z0-9_]{3,40}")
        || password == null
        || password.length() < 8
        || password.length() > 60) {
      throw Support.bad("用户名为 3–40 位字母数字下划线，密码为 8–60 个字符");
    }
    String id = Support.id();
    try {
      db.update(
          "INSERT INTO app_user(id,username,password_hash) VALUES(?,?,?)",
          id,
          name,
          encoder.encode(password));
    } catch (DuplicateKeyException e) {
      throw Support.conflict("用户名已存在");
    }
    return token(id, name);
  }

  public Map<String, String> login(String name, String password) {
    var users = db.queryForList("SELECT * FROM app_user WHERE username=?", name);
    if (password == null
        || password.length() > 60
        || users.isEmpty()
        || !encoder.matches(password, (String) users.getFirst().get("password_hash"))) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
    }
    return token((String) users.getFirst().get("id"), name);
  }

  private Map<String, String> token(String user, String name) {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    String value = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    db.update(
        "INSERT INTO access_token(token_hash,user_id,expires_at) VALUES(?,?,?)",
        Support.hash(value),
        user,
        System.currentTimeMillis() + 7L * 86400000);
    return Map.of("token", value, "userId", user, "username", name);
  }

  public String user(String authorization) {
    if (authorization == null || !authorization.startsWith("Bearer ")) throw unauthorized();
    String hash = Support.hash(authorization.substring(7));
    var entry = readCache.getToken(hash, () -> db.query(
        "SELECT user_id,expires_at FROM access_token WHERE token_hash=? AND expires_at>?",
        rs -> rs.next() ? new ReadCache.TokenEntry(rs.getString("user_id"), rs.getLong("expires_at")) : null,
        hash, System.currentTimeMillis()));
    if (entry == null || entry.expiresAt() <= System.currentTimeMillis()) throw unauthorized();
    return entry.user();
  }

  private ResponseStatusException unauthorized() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录");
  }
}
