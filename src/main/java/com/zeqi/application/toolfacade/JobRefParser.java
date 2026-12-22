package com.zeqi.application.toolfacade;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 跨 7 平台统一复合岗位句柄解析器（防多平台自增 ID 撞车与多参数错指）。
 * <p>
 * 标准格式：{@code "<platform>:<jobKey>"}（如 {@code "boss:e7a1..."}）。
 * 安全约束：
 * <ul>
 *     <li>明确提供的 {@code job_ref} 或 {@code job_key} 查不到时直接报错，绝不静默回退到其他 {@code job_id}；</li>
 *     <li>同时传入多个标识（如 {@code job_ref + job_id} 或 {@code job_ref + platform}）时必须校验指向完全一致，不一致直接报错拒绝。</li>
 * </ul>
 */
public final class JobRefParser {

    private JobRefParser() {}

    public record ResolvedJob(
            String platform,
            String jobRef,
            CanonicalJob job
    ) {}

    public static String format(String platform, String jobKey, Long fallbackRowId) {
        String p = ScoringModels.normalizePlatform(platform);
        if (jobKey != null && !jobKey.isBlank()) {
            return p + ":" + jobKey.trim();
        }
        if (fallbackRowId != null && fallbackRowId > 0) {
            return p + ":id:" + fallbackRowId;
        }
        return p + ":unknown";
    }

    public static ResolvedJob resolve(
            PlatformJobAdapterRegistry registry,
            String rawJobRef,
            String rawPlatform,
            Long rawJobId,
            String rawJobKey
    ) {
        if (registry == null) {
            throw new IllegalStateException("岗位平台适配器尚未就绪");
        }

        String jobRef = trimToNull(rawJobRef);
        String explicitPlatform = trimToNull(rawPlatform) != null ? ScoringModels.normalizePlatform(rawPlatform) : null;
        String explicitJobKey = trimToNull(rawJobKey);
        Long explicitJobId = rawJobId != null && rawJobId > 0 ? rawJobId : null;

        ResolvedJob resolved;

        // 1. 优先严格解析 job_ref（失效直接报错，绝不回退到另一个 job_id）
        if (jobRef != null) {
            resolved = resolveByJobRefStrictly(registry, jobRef, explicitPlatform);
        } else if (explicitPlatform != null) {
            // 2. 显式 platform + (jobKey / jobId)
            if (explicitJobKey != null) {
                resolved = resolveWithinPlatformByKey(registry, explicitPlatform, explicitJobKey);
            } else if (explicitJobId != null) {
                resolved = requireByRowId(registry, explicitPlatform, explicitJobId);
            } else {
                throw new IllegalArgumentException("请提供 job_ref，或提供 platform 与 job_id / job_key");
            }
        } else if (explicitJobKey != null) {
            // 3. 仅有 jobKey 无 platform
            resolved = findUniqueByKeyAcrossPlatforms(registry, explicitJobKey);
        } else if (explicitJobId != null) {
            // 4. 仅有纯数字 jobId（无 platform）：跨平台防撞车校验
            resolved = findUniqueByIdAcrossPlatforms(registry, explicitJobId);
        } else {
            throw new IllegalArgumentException("请提供岗位标识 job_ref（如 \"boss:<jobKey>\"）或 platform + job_id");
        }

        // 多标识一致性交叉校验：凡调用方同时传入的其他标识必须全部与已解析岗位一致
        verifyConsistency(resolved, explicitPlatform, explicitJobId, explicitJobKey);
        return resolved;
    }

    private static ResolvedJob resolveByJobRefStrictly(
            PlatformJobAdapterRegistry registry,
            String jobRef,
            String explicitPlatform
    ) {
        int hashIdx = jobRef.indexOf('#');
        if (hashIdx > 0) {
            String p = ScoringModels.normalizePlatform(jobRef.substring(0, hashIdx));
            if (explicitPlatform != null && !p.equals(explicitPlatform)) {
                throw new IllegalArgumentException("job_ref 平台（" + p + "）与 platform 参数（" + explicitPlatform + "）不一致");
            }
            Long rowId = parsePositiveLong(jobRef.substring(hashIdx + 1));
            if (rowId == null) {
                throw new IllegalArgumentException("无效的岗位句柄格式：" + jobRef);
            }
            return requireByRowId(registry, p, rowId);
        }

        int colonIdx = jobRef.indexOf(':');
        if (colonIdx > 0) {
            String p = ScoringModels.normalizePlatform(jobRef.substring(0, colonIdx));
            if (explicitPlatform != null && !p.equals(explicitPlatform)) {
                throw new IllegalArgumentException("job_ref 平台（" + p + "）与 platform 参数（" + explicitPlatform + "）不一致");
            }
            String rest = jobRef.substring(colonIdx + 1).trim();
            if (rest.isEmpty()) {
                throw new IllegalArgumentException("无效的岗位句柄格式：" + jobRef);
            }
            if (rest.startsWith("id:")) {
                Long rowId = parsePositiveLong(rest.substring(3));
                if (rowId == null) {
                    throw new IllegalArgumentException("无效的岗位句柄格式：" + jobRef);
                }
                return requireByRowId(registry, p, rowId);
            }
            return resolveWithinPlatformByKey(registry, p, rest);
        }

        // 无分隔符的纯数字 job_ref
        Long asNum = parsePositiveLong(jobRef);
        if (asNum != null) {
            return explicitPlatform != null
                    ? requireByRowId(registry, explicitPlatform, asNum)
                    : findUniqueByIdAcrossPlatforms(registry, asNum);
        }

        // 无分隔符的字符串 jobKey
        return explicitPlatform != null
                ? resolveWithinPlatformByKey(registry, explicitPlatform, jobRef)
                : findUniqueByKeyAcrossPlatforms(registry, jobRef);
    }

    private static void verifyConsistency(
            ResolvedJob resolved,
            String explicitPlatform,
            Long explicitJobId,
            String explicitJobKey
    ) {
        if (explicitPlatform != null && !explicitPlatform.equals(resolved.platform())) {
            throw new IllegalArgumentException(
                    "岗位标识冲突：解析目标属于「" + resolved.platform() + "」，与传入 platform=「" + explicitPlatform + "」不一致");
        }
        if (explicitJobId != null && !Objects.equals(resolved.job().getId(), explicitJobId)) {
            throw new IllegalArgumentException(
                    "岗位标识冲突：解析目标 ID=" + resolved.job().getId() + "，与传入 job_id=" + explicitJobId + " 不一致");
        }
        if (explicitJobKey != null && !explicitJobKey.equals(trimToNull(resolved.job().getJobKey()))) {
            throw new IllegalArgumentException(
                    "岗位标识冲突：解析目标 job_key 与传入 job_key=" + explicitJobKey + " 不一致");
        }
    }

    private static ResolvedJob resolveWithinPlatformByKey(
            PlatformJobAdapterRegistry registry,
            String platform,
            String key
    ) {
        PlatformJobAdapter adapter = registry.getRequired(platform);
        // 严格按业务键 job_key 查找，绝不将纯数字业务键静默回退到数据库自增行 ID（行 ID 仅允许显式 platform:id:<id> / platform#<id> / platform + job_id）
        CanonicalJob byKey = adapter.getJobByKey(key);
        if (byKey != null) {
            return new ResolvedJob(platform, format(platform, byKey.getJobKey(), byKey.getId()), byKey);
        }
        throw new IllegalArgumentException("未在平台「" + ScoringModels.platformLabel(platform) + "」找到对应岗位：" + key);
    }

    private static ResolvedJob requireByRowId(PlatformJobAdapterRegistry registry, String platform, Long rowId) {
        PlatformJobAdapter adapter = registry.getRequired(platform);
        CanonicalJob job = adapter.getJobById(rowId);
        if (job == null) {
            throw new IllegalArgumentException("未在平台「" + ScoringModels.platformLabel(platform) + "」找到岗位 ID=" + rowId);
        }
        return new ResolvedJob(platform, format(platform, job.getJobKey(), job.getId()), job);
    }

    private static ResolvedJob findUniqueByKeyAcrossPlatforms(PlatformJobAdapterRegistry registry, String key) {
        List<ResolvedJob> hits = new ArrayList<>();
        for (PlatformJobAdapter adapter : registry.listAllAdapters()) {
            CanonicalJob found = adapter.getJobByKey(key);
            if (found != null) {
                hits.add(new ResolvedJob(
                        adapter.platform(),
                        format(adapter.platform(), found.getJobKey(), found.getId()),
                        found
                ));
            }
        }
        if (hits.size() == 1) {
            return hits.get(0);
        }
        if (hits.size() > 1) {
            List<String> refs = hits.stream().map(ResolvedJob::jobRef).toList();
            throw new IllegalArgumentException("该 job_key 在多个平台均存在，请传完整 job_ref（候选：" + String.join(", ", refs) + "）");
        }
        throw new IllegalArgumentException("未找到岗位：" + key);
    }

    private static ResolvedJob findUniqueByIdAcrossPlatforms(PlatformJobAdapterRegistry registry, Long rowId) {
        List<ResolvedJob> hits = new ArrayList<>();
        for (PlatformJobAdapter adapter : registry.listAllAdapters()) {
            CanonicalJob found = adapter.getJobById(rowId);
            if (found != null) {
                hits.add(new ResolvedJob(
                        adapter.platform(),
                        format(adapter.platform(), found.getJobKey(), found.getId()),
                        found
                ));
            }
        }
        if (hits.size() == 1) {
            return hits.get(0);
        }
        if (hits.size() > 1) {
            List<String> refs = hits.stream().map(ResolvedJob::jobRef).toList();
            throw new IllegalArgumentException(
                    "纯数字 job_id=" + rowId + " 在多个平台均存在，请改传完整 job_ref（候选：" + String.join(", ", refs) + "）");
        }
        throw new IllegalArgumentException("未找到岗位：job_id=" + rowId);
    }

    private static String trimToNull(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            long val = Long.parseLong(raw.trim());
            return val > 0 ? val : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static Optional<String> tryNormalizePlatform(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        try {
            return Optional.of(ScoringModels.normalizePlatform(raw));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
