package com.jujin.harness.profile;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 投资者画像存储 - 持久化用户画像到本地文件
 *
 * <p>存储位置: ~/.free-harness/store/profiles/{userId}.json
 */
public final class UserProfileStore {

    private static final Logger LOG = LoggerFactory.getLogger(UserProfileStore.class);
    private final Path profilesDir;

    public UserProfileStore(@Inject("appDir") Path appDir) {
        this.profilesDir = appDir.resolve("store/profiles");
        try {
            Files.createDirectories(this.profilesDir);
        } catch (IOException e) {
            LOG.warn("Failed to create profiles directory: {}", e.getMessage());
        }
    }

    /** 存储文件名守卫 — userId 来自任意 HTTP query/body，normalize 后必须仍在 profiles 目录内。 */
    private Path fileFor(String userId) {
        Path p = profilesDir.resolve(userId + ".json").normalize();
        if (!p.startsWith(profilesDir)) {
            throw new IllegalArgumentException("unsafe userId: " + userId);
        }
        return p;
    }

    /**
     * 保存画像
     */
    public void save(InvestorProfile profile) {
        if (!profile.isValid()) {
            LOG.warn("Invalid profile, skipping save: {}", profile);
            return;
        }

        Path file = fileFor(profile.userId());
        try {
            String json = JsonUtils.stringify(profile);
            Path tmpFile = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmpFile, json);
            Files.move(tmpFile, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            LOG.info("Profile saved for user: {}", profile.userId());
        } catch (IOException e) {
            LOG.error("Failed to save profile for {}: {}", profile.userId(), e.getMessage(), e);
        }
    }

    /**
     * 加载画像
     */
    public Optional<InvestorProfile> load(String userId) {
        Path file = fileFor(userId);
        if (!Files.exists(file)) {
            LOG.debug("Profile not found for user: {}", userId);
            return Optional.empty();
        }

        try {
            String json = Files.readString(file);
            // JsonUtils.parse返回JsonObject，需要手动转换
            var jsonObj = JsonUtils.parse(json);
            InvestorProfile profile = parseProfile(jsonObj);
            LOG.info("Profile loaded for user: {}", userId);
            return Optional.of(profile);
        } catch (IOException e) {
            LOG.error("Failed to load profile for {}: {}", userId, e.getMessage(), e);
            return Optional.empty();
        }
    }

    /**
     * 从JsonObject解析InvestorProfile
     */
    private InvestorProfile parseProfile(Object jsonObj) {
        if (!(jsonObj instanceof com.jujin.freeway.commons.json.JsonObject)) {
            throw new IllegalArgumentException("Expected JsonObject, got: " + jsonObj.getClass());
        }

        var json = (com.jujin.freeway.commons.json.JsonObject) jsonObj;

        return new InvestorProfile(
            json.get("userId").toString(),
            InvestorProfile.RiskTolerance.valueOf(json.get("riskTolerance").toString()),
            InvestorProfile.InvestmentHorizon.valueOf(json.get("horizon").toString()),
            parseStyle(json.get("style").toString()),
            new BigDecimal(json.get("totalCapital").toString()),
            new BigDecimal(json.get("maxSinglePosition").toString()),
            json.get("createdAt") != null ? LocalDateTime.parse(json.get("createdAt").toString()) : null,
            json.get("updatedAt") != null ? LocalDateTime.parse(json.get("updatedAt").toString()) : null
        );
    }

    /** 兼容旧画像：曾用的 BALANCED（均衡）已重命名为 TREND（趋势）。 */
    private static InvestorProfile.InvestmentStyle parseStyle(String raw) {
        if ("BALANCED".equals(raw)) return InvestorProfile.InvestmentStyle.TREND;
        return InvestorProfile.InvestmentStyle.valueOf(raw);
    }

    /**
     * 删除画像
     */
    public boolean delete(String userId) {
        Path file = fileFor(userId);
        try {
            boolean deleted = Files.deleteIfExists(file);
            if (deleted) {
                LOG.info("Profile deleted for user: {}", userId);
            }
            return deleted;
        } catch (IOException e) {
            LOG.error("Failed to delete profile for {}: {}", userId, e.getMessage(), e);
            return false;
        }
    }

    /**
     * 检查画像是否存在
     */
    public boolean exists(String userId) {
        return Files.exists(fileFor(userId));
    }
}
