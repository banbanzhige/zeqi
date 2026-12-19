package com.zeqi.worker.gxrc;

import com.microsoft.playwright.Page;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformResumeProvider;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * 广西人才网（gxrc）「在线简历」单向只读同步实现（M3.3 / 调研 3.5）。
 * <p>
 * 严格遵循红线：
 * 1. 先核验 my.gxrc.com 身份与 SHA-256 切号守卫，再读取 /api/resume/resumelist -> /api/resume/resumeinfo?resumeid=<id>；
 * 2. 分别处理无简历、多份默认标记冲突、仅附件简历、不完整内容、401 未登录和接口异常（空响应绝不触发清空）；
 * 3. 仅抽取允许模块（career / education 含嵌套 education[].practiceList / work / project / technology / language / train / certificate / description），
 *    剔除直接 PII 与联系方式，并经 ResumeSanitizer 二次脱敏；
 * 4. 附件接口（/api/attachment/attachmentlist）仅读取可用数量/名称提示，严禁自动下载或上传附件。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GxrcPlatformResumeProvider implements PlatformResumeProvider {

    public static final String RESUME_LIST_URL = "https://my.gxrc.com/api/resume/resumelist";
    public static final String RESUME_INFO_PREFIX = "https://my.gxrc.com/api/resume/resumeinfo?resumeid=";
    public static final String ATTACHMENT_LIST_URL = "https://my.gxrc.com/api/attachment/attachmentlist";

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private GxrcService gxrcService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    public void setGxrcServiceForTesting(GxrcService gxrcService) {
        this.gxrcService = gxrcService;
    }

    public void setPlatformRiskCooldownForTesting(PlatformRiskCooldown platformRiskCooldown) {
        this.platformRiskCooldown = platformRiskCooldown;
    }

    @Override
    public boolean supportsResumeSync(String platform) {
        return ScoringModels.PLATFORM_GXRC.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public PlatformResumeFetchResult fetchOnlineResume(String platform) {
        if (playwrightManager == null) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "浏览器管理器未就绪");
        }
        if (!playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC)
                && !playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC)) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "请先登录广西人才网后再同步在线简历");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(ScoringModels.PLATFORM_GXRC, this::fetchOnlineResumeInTab);
        } catch (Exception e) {
            log.warn("广西人才网只读同步在线简历失败: {}", e.getMessage());
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "读取广西人才网在线简历失败，请确认登录状态后重试");
        }
    }

    PlatformResumeFetchResult fetchOnlineResumeInTab(Page page) {
        if (page == null) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "浏览器标签页未就绪");
        }
        if (!GxrcReadPage.isSameOriginHost(safeUrl(page), GxrcReadPage.HOST_MY)) {
            GxrcReadPage nav = GxrcReadPage.navigateSameOrigin(page, GxrcPlatformFeedProvider.MY_HOME_URL, GxrcReadPage.HOST_MY, 600);
            PlatformResumeFetchResult interrupt = checkInterrupt(nav);
            if (interrupt != null) return interrupt;
        }

        // 1. 先核对 /api/my/info 与切号守卫
        GxrcReadPage infoResp = GxrcReadPage.getJsonSameOrigin(page, GxrcPlatformFeedProvider.MY_INFO_API_URL, GxrcReadPage.HOST_MY);
        PlatformResumeFetchResult interrupt = checkInterrupt(infoResp);
        if (interrupt != null) return interrupt;
        if (!infoResp.ok() || infoResp.statusCode() != 200) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "未能确认广西人才网个人中心身份，请稍后重试");
        }
        String myDefaultResumeId = null;
        try {
            JSONObject infoRoot = new JSONObject(infoResp.body().trim());
            if (infoRoot.optInt("code", 0) == 401) {
                if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
                return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                        PlatformResumeModels.STATUS_NOT_LOGGED_IN, "广西人才网登录态已失效，请重新登录");
            }
            JSONObject data = infoRoot.optJSONObject("data");
            if (infoRoot.optInt("code", 0) != 1 || data == null) {
                return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                        PlatformResumeModels.STATUS_ERROR, "广西人才网个人中心响应异常，已保留本地简历");
            }
            String seekerId = firstPositiveNumeric(data.opt("jobSeekerID"), data.opt("jobSeekerId"), data.opt("userId"));
            if (!isNonBlank(seekerId)) {
                seekerId = GxrcPlatformFeedProvider.probeSeekerIdViaSearchOrigin(playwrightManager);
            }
            if (isNonBlank(seekerId)) {
                if (gxrcService != null) {
                    GxrcService.AccountGuardResult guard = gxrcService.verifyOrRecordAccountFingerprint(seekerId);
                    if (!guard.isAllowed()) {
                        return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                                PlatformResumeModels.STATUS_ERROR, guard.message());
                    }
                }
            } else {
                return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                        PlatformResumeModels.STATUS_ERROR,
                        "未能核验广西人才网当前登录账号身份（无法确认是否切号），已暂停在线简历同步并保留本地简历");
            }
            myDefaultResumeId = firstPositiveNumeric(
                    data.opt("defaultResumeId"), data.opt("defaultResumeID"), data.opt("resumeId"), data.opt("resumeID"));
        } catch (Exception e) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "解析广西人才网账号信息失败，已保留本地简历");
        }

        // 2. 读取在线简历列表（/api/resume/resumelist）与附件概览（只读提示，不下载不上传）
        GxrcReadPage listResp = GxrcReadPage.getJsonSameOrigin(page, RESUME_LIST_URL, GxrcReadPage.HOST_MY);
        interrupt = checkInterrupt(listResp);
        if (interrupt != null) return interrupt;
        if (!listResp.ok() || listResp.statusCode() != 200) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "读取广西人才网在线简历列表失败，已保留本地简历");
        }

        List<String> attachments = new ArrayList<>();
        GxrcReadPage attachResp = GxrcReadPage.getJsonSameOrigin(page, ATTACHMENT_LIST_URL, GxrcReadPage.HOST_MY);
        interrupt = checkInterrupt(attachResp);
        if (interrupt != null) return interrupt;
        if (attachResp != null && attachResp.ok() && attachResp.statusCode() == 200) {
            attachments.addAll(parseAttachmentHints(attachResp.body()));
        }

        ResumeSelection selection = selectTargetResume(listResp.body(), myDefaultResumeId);
        if (selection.loginRequired()) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "广西人才网登录态已失效，请重新登录");
        }
        if (!selection.validPayload()) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "广西人才网简历列表格式异常，已保留本地简历");
        }
        if (selection.conflictMessage() != null) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, selection.conflictMessage());
        }
        if (!isNonBlank(selection.resumeId())) {
            if (!attachments.isEmpty() || selection.attachmentCountHint() > 0) {
                return new PlatformResumeFetchResult(
                        ScoringModels.PLATFORM_GXRC,
                        PlatformResumeModels.STATUS_EMPTY,
                        "广西人才网当前仅检测到附件简历（未创建可同步的在线文本简历），请在「简历中心」直接导入本地 PDF / Word 原件",
                        "广西人才网在线简历",
                        null,
                        PlatformResumeModels.SOURCE_ONLINE_RESUME,
                        attachments
                );
            }
            return new PlatformResumeFetchResult(
                    ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_EMPTY,
                    "未在广西人才网检测到在线简历，请先在官网创建简历或直接上传本地 PDF / Word 简历",
                    "广西人才网在线简历",
                    null,
                    PlatformResumeModels.SOURCE_ONLINE_RESUME,
                    attachments
            );
        }

        // 3. 读取完整结构化简历正文（/api/resume/resumeinfo?resumeid=<id>）
        GxrcReadPage detailResp = GxrcReadPage.getJsonSameOrigin(page, RESUME_INFO_PREFIX + selection.resumeId(), GxrcReadPage.HOST_MY);
        interrupt = checkInterrupt(detailResp);
        if (interrupt != null) return interrupt;
        if (!detailResp.ok() || detailResp.statusCode() != 200) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_ERROR, "读取广西人才网在线简历正文失败，已保留本地简历");
        }

        if (!matchesResumeDetail(selection, detailResp.body())) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC, PlatformResumeModels.STATUS_ERROR,
                    "官网返回的简历与所选默认简历不一致，已保留原有母版，请刷新后重试");
        }
        String title = isNonBlank(selection.resumeTitle()) ? selection.resumeTitle() : "广西人才网在线简历";
        String markdown = buildSanitizedMarkdownFromResumeInfoJson(detailResp.body(), title);
        if (markdown == null) {
            boolean attachmentOnly = !attachments.isEmpty() || selection.attachmentCountHint() > 0;
            String msg = attachmentOnly
                    ? "广西人才网在线文本简历内容较少，检测到关联附件简历；为保护排版质量，请直接导入本地 PDF / Word 原件"
                    : "广西人才网在线简历正文内容不完整，建议先在官网完善在线简历或直接导入本地 PDF / Word 原件";
            return new PlatformResumeFetchResult(
                    ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_EMPTY,
                    msg,
                    title,
                    null,
                    PlatformResumeModels.SOURCE_ONLINE_RESUME,
                    attachments
            );
        }

        String successMsg = attachments.isEmpty()
                ? "已从广西人才网同步在线简历（已完成本地脱敏）"
                : ("已从广西人才网同步在线简历（检测到 " + attachments.size() + " 份官网附件提示，未自动下载）");
        String identity = GxrcService.hashAccountIdentity("resume:" +
                com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(selection.resumeGuid()));
        return new PlatformResumeFetchResult(ScoringModels.PLATFORM_GXRC, PlatformResumeModels.STATUS_SUCCESS,
                successMsg, title, markdown, PlatformResumeModels.SOURCE_ONLINE_RESUME, List.copyOf(attachments), identity);
    }

    // ==================== 纯函数解析与脱敏（可离线单测） ====================

    public record ResumeSelection(
            boolean validPayload,
            boolean loginRequired,
            String resumeId,
            String resumeGuid,
            String resumeTitle,
            int attachmentCountHint,
            String conflictMessage
    ) {}

    /**
     * 解析 /api/resume/resumelist 并按确定性规则选出唯一默认在线简历：
     * - 存在多个默认项或与 /api/my/info.defaultResumeId 不一致时，返回冲突错误，避免误覆写绑定母版；
     * - 没有任何在线简历时返回空 selection（由调用方区分 STATUS_ATTACHMENT_ONLY vs STATUS_EMPTY）。
     */
    public static ResumeSelection selectTargetResume(String listJson, String myInfoDefaultResumeId) {
        if (!isNonBlank(listJson)) {
            return new ResumeSelection(false, false, null, null, null, 0, null);
        }
        try {
            JSONObject root = new JSONObject(listJson.trim());
            int code = root.optInt("code", 0);
            if (code == 401) {
                return new ResumeSelection(false, true, null, null, null, 0, null);
            }
            if (code != 1) {
                return new ResumeSelection(false, false, null, null, null, 0, null);
            }
            JSONArray list = GxrcPlatformFeedProvider.extractResumeListArray(root);
            if (list == null) {
                return new ResumeSelection(false, false, null, null, null, 0, null);
            }
            int totalAttachHint = 0;
            boolean invalidDefault = false;
            List<JSONObject> validItems = new ArrayList<>();
            List<JSONObject> defaultItems = new ArrayList<>();
            JSONObject myInfoMatched = null;

            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                totalAttachHint += Math.max(0, item.optInt("attachmentCount", 0));
                String rid = firstPositiveNumeric(item.opt("resumeId"), item.opt("resumeID"), item.opt("id"));
                boolean markedDefault = isTruthyFlag(item.opt("isDefault")) || isTruthyFlag(item.opt("defaultFlag"));
                if (!isNonBlank(rid)) {
                    if (markedDefault) invalidDefault = true;
                    continue;
                }
                validItems.add(item);
                if (isNonBlank(myInfoDefaultResumeId) && myInfoDefaultResumeId.trim().equals(rid)) {
                    myInfoMatched = item;
                }
                if (isTruthyFlag(item.opt("isDefault")) || isTruthyFlag(item.opt("defaultFlag"))) {
                    defaultItems.add(item);
                }
            }

            if (validItems.isEmpty() && !invalidDefault) {
                return new ResumeSelection(true, false, null, null, null, totalAttachHint, null);
            }
            if (invalidDefault || defaultItems.size() > 1 || (isNonBlank(myInfoDefaultResumeId)
                    && (myInfoMatched == null || (!defaultItems.isEmpty() && defaultItems.getFirst() != myInfoMatched)))) {
                return new ResumeSelection(true, false, null, null, null, totalAttachHint,
                        "官网的默认简历信息有冲突，请确认唯一默认简历后再同步。原有母版已保留");
            }
            JSONObject chosen = defaultItems.isEmpty() ? myInfoMatched : defaultItems.getFirst();
            // 已验证 0 为未完成、2 为可用；未知状态不冒险覆盖已有母版。其他草稿不影响所选简历。
            if (chosen == null || chosen.optInt("resumeState", -1) != 2 || chosen.optBoolean("isAttachment", false)
                    || com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(chosen.optString("resumeGuid")) == null) {
                return new ResumeSelection(true, false, null, null, null, totalAttachHint,
                        "未找到可用的默认在线简历，请先在广西人才网确认默认简历并完善内容");
            }
            return toSelection(chosen, totalAttachHint);
        } catch (Exception e) {
            return new ResumeSelection(false, false, null, null, null, 0, null);
        }
    }

    public static boolean matchesResumeDetail(ResumeSelection selection, String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONObject data = root.getJSONObject("data");
            if (root.optInt("code", 0) != 1 || selection == null || selection.resumeId() == null) return false;
            String guid = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(selection.resumeGuid());
            String actual = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(data.optString("resumeGuid"));
            if (guid == null || !guid.equals(actual)) return false;
            for (JSONObject part : new JSONObject[]{data, data.optJSONObject("career"), data.optJSONObject("baseInfo")}) {
                if (part == null) continue;
                String id = firstPositiveNumeric(part.opt("resumeId"), part.opt("resumeID"));
                if (isNonBlank(id) && !selection.resumeId().equals(id)) return false;
            }
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static ResumeSelection toSelection(JSONObject item, int attachHint) {
        String rid = firstPositiveNumeric(item.opt("resumeId"), item.opt("resumeID"), item.opt("id"));
        String rguid = optText(item, "resumeGuid");
        String title = GxrcCollector.stripHtml(firstNonBlank(optText(item, "resumeName"), optText(item, "title")));
        return new ResumeSelection(true, false, rid, isNonBlank(rguid) ? rguid : null,
                isNonBlank(title) ? title : "广西人才网在线简历", attachHint, null);
    }

    /**
     * 解析 /api/attachment/attachmentlist，仅返回脱敏文件名/提示（严禁下载链接或自动拉取原文件）。
     */
    public static List<String> parseAttachmentHints(String attachJson) {
        if (!isNonBlank(attachJson)) return List.of();
        try {
            JSONObject root = new JSONObject(attachJson.trim());
            if (root.optInt("code", 0) != 1) return List.of();
            JSONArray arr = null;
            Object dataObj = root.opt("data");
            if (dataObj instanceof JSONArray a) arr = a;
            else if (dataObj instanceof JSONObject d) {
                if (d.opt("items") instanceof JSONArray a) arr = a;
                else if (d.opt("list") instanceof JSONArray a) arr = a;
                else if (d.opt("attachmentList") instanceof JSONArray a) arr = a;
            }
            if (arr == null || arr.isEmpty()) return List.of();
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it == null) continue;
                String name = GxrcCollector.stripHtml(firstNonBlank(
                        optText(it, "fileName"), optText(it, "attachmentName"), optText(it, "name"), optText(it, "title")));
                if (isNonBlank(name)) {
                    String safeName = ResumeSanitizer.sanitizeForExternalAi(name).trim();
                    if (!safeName.isEmpty() && !out.contains(safeName)) {
                        out.add(safeName);
                    }
                }
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 将 /api/resume/resumeinfo JSON 组装为严格脱敏的结构化 Markdown：
     * - 仅允许职业相关模块（career / education 含 education[].practiceList / work / project / technology / language / train / certificate / description）；
     * - 严禁拼入 baseInfo 中的姓名、手机号、邮箱、微信号、身份证号、详细住址等直接 PII，仅可选提取工作年限/学历/求职状态；
     * - 最终统一经 ResumeSanitizer 脱敏并做有效字数校验。
     */
    public static String buildSanitizedMarkdownFromResumeInfoJson(String resumeInfoJson, String title) {
        if (!isNonBlank(resumeInfoJson)) return null;
        try {
            JSONObject root = new JSONObject(resumeInfoJson.trim());
            if (root.optInt("code", 0) != 1) return null;
            JSONObject data = root.optJSONObject("data");
            if (data == null) return null;

            StringBuilder sb = new StringBuilder();
            String safeTitle = isNonBlank(title) ? ResumeSanitizer.sanitizeForExternalAi(title).trim() : "广西人才网在线简历";
            sb.append("# ").append(safeTitle).append("\n\n");

            // 可选非 PII 职业概览（仅工作年限/最高学历/当前状态，绝不读姓名/电话/邮箱/微信/身份证/住址）
            // my.gxrc.com /api/resume/resumeinfo 真实字段：workYear、talentDegreeName、talentDegree/degreeId、residencyStr、tags
            JSONObject baseInfo = data.optJSONObject("baseInfo");
            String eduOverview = "";
            String workYearsOverview = "";
            String curCityOverview = "";
            if (baseInfo != null) {
                eduOverview = GxrcCollector.stripHtml(firstNonBlank(
                        optText(baseInfo, "talentDegreeName"),
                        optText(baseInfo, "degreeName"),
                        optText(baseInfo, "educationName"),
                        optText(baseInfo, "education"),
                        GxrcDictionaries.degreeLabelByCode(baseInfo.opt("talentDegree")),
                        GxrcDictionaries.degreeLabelByCode(baseInfo.opt("degreeId"))
                ));
                workYearsOverview = formatWorkYearOverview(firstNonBlank(
                        optText(baseInfo, "workYear"),
                        optText(baseInfo, "workAgeName"),
                        optText(baseInfo, "workYears")
                ));
                curCityOverview = sanitizeOverviewCity(GxrcCollector.stripHtml(firstNonBlank(
                        optText(baseInfo, "residencyStr"),
                        optText(baseInfo, "livePlaceName"),
                        optText(baseInfo, "currentCity")
                )));
            }
            // 若 baseInfo 缺最高学历，从 education[] 回退提取最高学历（支持 education 字段与 degreeId 351-360 字典码）
            JSONArray eduArr = asJsonArray(data.opt("education"));
            if (!isNonBlank(eduOverview) && eduArr != null) {
                eduOverview = resolveHighestEducationDegree(eduArr);
            }
            List<String> overview = new ArrayList<>();
            if (isNonBlank(eduOverview)) overview.add("最高学历：" + eduOverview);
            if (isNonBlank(workYearsOverview)) overview.add("工作年限：" + workYearsOverview);
            if (isNonBlank(curCityOverview)) overview.add("所在地区：" + curCityOverview);
            List<String> profileTags = readStringList(data.opt("tags"));
            if (profileTags.isEmpty() && baseInfo != null) {
                profileTags = readStringList(baseInfo.opt("tags"));
            }
            if (!overview.isEmpty() || !profileTags.isEmpty()) {
                sb.append("## 基本概况\n");
                if (!overview.isEmpty()) {
                    sb.append("- ").append(String.join(" | ", overview)).append("\n");
                }
                if (!profileTags.isEmpty()) {
                    sb.append("- 个人标签：").append(String.join("、", profileTags)).append("\n");
                }
                sb.append("\n");
            }

            // 1. 求职意向（career）
            appendCareerSection(sb, data.optJSONObject("career"));

            // 2. 工作/实习经历（work）
            appendWorkSection(sb, asJsonArray(data.opt("work")));

            // 3. 项目经历（project）
            appendProjectSection(sb, asJsonArray(data.opt("project")));

            // 4. 教育经历（education，含嵌套 education[].practiceList 在校实践）
            appendEducationSection(sb, eduArr);

            // 5. 技能特长（technology：真实字段 techName / techLevel / monthUsed）
            appendTechnologySection(sb, asJsonArray(data.opt("technology")));

            // 6. 语言能力（language：真实字段 langName / langLevel / lsLevel / rwLevel）
            appendLanguageSection(sb, asJsonArray(data.opt("language")));

            // 7. 培训经历（train：真实字段 trainCourse / trainInstitution / trainBeginTime / trainEndTime / trainingDescription）
            appendTrainSection(sb, asJsonArray(data.opt("train")));

            // 8. 资格证书（certificate：真实字段 certName / getTime / certTypeTitle / certTypeLevelName）
            appendCertificateSection(sb, asJsonArray(data.opt("certificate")));

            // 9. 自我描述/个人介绍（description：真实为数组 [{desName, desContent}]，兼容字符串/对象）
            appendDescriptionSection(sb, data.opt("description"));

            // 10. 其他技能（otherAbility：drivingLicense / computerLevel）
            appendOtherAbilitySection(sb, data.optJSONObject("otherAbility"));

            String rawBody = sb.toString().trim();
            // 剔除标题行后检查真实内容长度
            int firstBreak = rawBody.indexOf("\n\n");
            String bodyWithoutHeading = firstBreak >= 0 ? rawBody.substring(firstBreak).trim() : "";
            if (PlatformWebReadUtils.countEffectiveChars(bodyWithoutHeading) < PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS) {
                return null;
            }
            return ResumeSanitizer.sanitizeForExternalAi(rawBody).trim();
        } catch (Exception e) {
            return null;
        }
    }

    private static void appendCareerSection(StringBuilder sb, JSONObject career) {
        if (career == null) return;
        List<String> lines = new ArrayList<>();
        List<String> roles = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            String r = GxrcCollector.stripHtml(optText(career, "expectCareer" + i + "Name"));
            if (isNonBlank(r) && !roles.contains(r)) roles.add(r);
        }
        if (!roles.isEmpty()) lines.add("- 期望岗位：" + String.join("、", roles));

        List<String> cities = readStringList(career.opt("expectWorkPlaceName"));
        if (!cities.isEmpty()) lines.add("- 期望地区：" + String.join("、", cities));

        List<String> industries = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            for (String ind : readStringList(career.opt("expectIndustry" + i + "Names"))) {
                if (isNonBlank(ind) && !industries.contains(ind)) industries.add(ind);
            }
        }
        if (!industries.isEmpty()) lines.add("- 期望行业：" + String.join("、", industries));

        String sal = GxrcPlatformFeedProvider.parseCareerSalary(career).salaryDesc();
        if (isNonBlank(sal)) lines.add("- 期望薪资：" + sal);

        String ws = GxrcCollector.stripHtml(optText(career, "workingState"));
        if (isNonBlank(ws)) lines.add("- 求职状态：" + ws);

        if (!lines.isEmpty()) {
            sb.append("## 求职意向\n").append(String.join("\n", lines)).append("\n\n");
        }
    }

    private static void appendWorkSection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        StringBuilder block = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject w = arr.optJSONObject(i);
            if (w == null) continue;
            // my.gxrc.com 真实字段：entName / positionName / department / timeRang (or experienceStartTime~experienceFinishTime) /
            // workIndustryName / workPropertyName / keywordIds[].keywordName / positionDescription / jobPerformance / higherUp / underlingNum
            String company = GxrcCollector.stripHtml(firstNonBlank(
                    optText(w, "entName"), optText(w, "enterpriseName"), optText(w, "companyName")));
            String role = GxrcCollector.stripHtml(firstNonBlank(
                    optText(w, "positionName"), optText(w, "position")));
            String period = normalizeDateRangeText(optText(w, "timeRang"));
            if (!isNonBlank(period)) {
                String start = firstNonBlank(optText(w, "experienceStartTime"), optText(w, "beginDate"), optText(w, "startDate"));
                String end = isTruthyFlag(w.opt("isToThisDay"))
                        ? ""
                        : firstNonBlank(optText(w, "experienceFinishTime"), optText(w, "endDate"), optText(w, "finishDate"));
                period = formatDateRange(start, end);
            }
            String dept = GxrcCollector.stripHtml(optText(w, "department"));
            String industry = GxrcCollector.stripHtml(firstNonBlank(optText(w, "workIndustryName"), optText(w, "industryName")));
            String workProp = GxrcCollector.stripHtml(optText(w, "workPropertyName"));
            String workPlace = GxrcCollector.stripHtml(optText(w, "workPlace"));
            List<String> keywords = readKeywordNames(w.opt("keywordIds"));
            String desc = cleanMultiline(firstNonBlank(
                    optText(w, "positionDescription"), optText(w, "workDescription"), optText(w, "jobDescription"),
                    optText(w, "description"), optText(w, "content")));
            String perf = cleanMultiline(firstNonBlank(optText(w, "jobPerformance"), optText(w, "workPerformance"), optText(w, "achievement")));
            if (!isNonBlank(company) && !isNonBlank(role) && !isNonBlank(desc) && !isNonBlank(perf)) continue;
            block.append("### ").append(joinNonBlank(" · ", company, role, dept));
            if (isNonBlank(period)) block.append("（").append(period).append("）");
            block.append("\n");
            String meta = joinNonBlank(" | ", industry, workProp, workPlace);
            if (isNonBlank(meta)) block.append("- 行业与岗位属性：").append(meta).append("\n");
            if (!keywords.isEmpty()) block.append("- 技能标签：").append(String.join("、", keywords)).append("\n");
            if (isNonBlank(desc)) block.append(desc).append("\n");
            if (isNonBlank(perf)) block.append("- 工作业绩：").append(perf).append("\n");
            block.append("\n");
        }
        if (!block.isEmpty()) {
            sb.append("## 工作经历\n").append(block);
        }
    }

    private static void appendProjectSection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        StringBuilder block = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p == null) continue;
            // my.gxrc.com 真实字段：projectName / beginTime / endTime / projectDescription / playRoleStr
            String name = GxrcCollector.stripHtml(firstNonBlank(optText(p, "projectName"), optText(p, "name")));
            String role = GxrcCollector.stripHtml(firstNonBlank(
                    optText(p, "projectRole"), optText(p, "role"), optText(p, "positionName"), optText(p, "playRoleStr")));
            String period = normalizeDateRangeText(optText(p, "timeRang"));
            if (!isNonBlank(period)) {
                period = formatDateRange(
                        firstNonBlank(optText(p, "beginTime"), optText(p, "beginDate"), optText(p, "startDate")),
                        firstNonBlank(optText(p, "endTime"), optText(p, "endDate"), optText(p, "finishDate")));
            }
            String desc = cleanMultiline(firstNonBlank(optText(p, "projectDescription"), optText(p, "description")));
            String duty = cleanMultiline(firstNonBlank(optText(p, "responsibility"), optText(p, "duty"), optText(p, "achievement")));
            if (!isNonBlank(name) && !isNonBlank(desc) && !isNonBlank(duty)) continue;
            block.append("### ").append(joinNonBlank(" · ", name, role));
            if (isNonBlank(period)) block.append("（").append(period).append("）");
            block.append("\n");
            if (isNonBlank(desc)) block.append("- 项目描述：").append(desc).append("\n");
            if (isNonBlank(duty)) block.append("- 个人职责与成果：").append(duty).append("\n");
            block.append("\n");
        }
        if (!block.isEmpty()) {
            sb.append("## 项目经历\n").append(block);
        }
    }

    private static void appendEducationSection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        StringBuilder block = new StringBuilder();
        StringBuilder practiceBlock = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.optJSONObject(i);
            if (e == null) continue;
            // my.gxrc.com 真实字段：school / specialityName / specialityInputName / education / degreeId / timeRang / fullTimeFlag / practiceList
            String school = GxrcCollector.stripHtml(firstNonBlank(optText(e, "school"), optText(e, "schoolName")));
            String major = GxrcCollector.stripHtml(firstNonBlank(
                    optText(e, "specialityName"), optText(e, "specialityInputName"), optText(e, "majorName"), optText(e, "major")));
            String degree = GxrcCollector.stripHtml(firstNonBlank(
                    optText(e, "education"), optText(e, "degreeName"), optText(e, "degree"),
                    GxrcDictionaries.degreeLabelByCode(e.opt("degreeId"))));
            String studyMode = e.has("fullTimeFlag") && !e.isNull("fullTimeFlag")
                    ? (isTruthyFlag(e.opt("fullTimeFlag")) ? "全日制" : "非全日制")
                    : "";
            String period = normalizeDateRangeText(optText(e, "timeRang"));
            if (!isNonBlank(period)) {
                period = formatDateRange(
                        firstNonBlank(optText(e, "experienceStartTime"), optText(e, "beginDate"), optText(e, "startDate")),
                        firstNonBlank(optText(e, "experienceFinishTime"), optText(e, "endDate"), optText(e, "finishDate")));
            }
            if (isNonBlank(school) || isNonBlank(major) || isNonBlank(degree)) {
                block.append("- ").append(joinNonBlank(" · ", school, major, degree, studyMode));
                if (isNonBlank(period)) block.append("（").append(period).append("）");
                block.append("\n");
            }
            // 实测 education[].practiceList 嵌套在教育经历中（真实时间字段拼写为 parcticeTimeSpan）
            JSONArray practices = asJsonArray(e.opt("practiceList"));
            if (practices != null) {
                for (int j = 0; j < practices.length(); j++) {
                    JSONObject pr = practices.optJSONObject(j);
                    if (pr == null) continue;
                    String pName = GxrcCollector.stripHtml(firstNonBlank(
                            optText(pr, "practiceName"), optText(pr, "name"), optText(pr, "title")));
                    String pPeriod = normalizeDateRangeText(firstNonBlank(
                            optText(pr, "parcticeTimeSpan"), optText(pr, "practiceTimeSpan")));
                    if (!isNonBlank(pPeriod)) {
                        pPeriod = formatDateRange(
                                firstNonBlank(optText(pr, "beginDate"), optText(pr, "startDate")),
                                firstNonBlank(optText(pr, "endDate"), optText(pr, "finishDate")));
                    }
                    String pDesc = cleanMultiline(firstNonBlank(
                            optText(pr, "practiceDescription"), optText(pr, "description"), optText(pr, "content")));
                    if (!isNonBlank(pName) && !isNonBlank(pDesc)) continue;
                    practiceBlock.append("- ").append(isNonBlank(pName) ? pName : "在校实践");
                    if (isNonBlank(pPeriod)) practiceBlock.append("（").append(pPeriod).append("）");
                    if (isNonBlank(pDesc)) practiceBlock.append("：").append(pDesc);
                    practiceBlock.append("\n");
                }
            }
        }
        if (!block.isEmpty()) {
            sb.append("## 教育经历\n").append(block).append("\n");
        }
        if (!practiceBlock.isEmpty()) {
            sb.append("## 在校实践与社团经历\n").append(practiceBlock).append("\n");
        }
    }

    private static void appendTrainSection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        StringBuilder block = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            // my.gxrc.com 真实字段：trainCourse / trainInstitution / trainBeginTime / trainEndTime / trainingDescription
            String course = GxrcCollector.stripHtml(firstNonBlank(optText(t, "trainCourse"), optText(t, "courseName"), optText(t, "name")));
            String org = GxrcCollector.stripHtml(firstNonBlank(optText(t, "trainInstitution"), optText(t, "trainOrg"), optText(t, "organization")));
            String period = formatDateRange(
                    firstNonBlank(optText(t, "trainBeginTime"), optText(t, "beginDate")),
                    firstNonBlank(optText(t, "trainEndTime"), optText(t, "endDate")));
            String desc = cleanMultiline(firstNonBlank(optText(t, "trainingDescription"), optText(t, "trainDescription"), optText(t, "description")));
            if (!isNonBlank(course) && !isNonBlank(org) && !isNonBlank(desc)) continue;
            block.append("- ").append(joinNonBlank(" · ", course, org));
            if (isNonBlank(period)) block.append("（").append(period).append("）");
            if (isNonBlank(desc)) block.append("：").append(desc);
            block.append("\n");
        }
        if (!block.isEmpty()) {
            sb.append("## 培训经历\n").append(block).append("\n");
        }
    }

    private static void appendTechnologySection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            Object raw = arr.opt(i);
            if (raw instanceof String s) {
                String clean = GxrcCollector.stripHtml(s);
                if (isNonBlank(clean)) lines.add("- " + clean);
            } else if (raw instanceof JSONObject o) {
                String name = GxrcCollector.stripHtml(firstNonBlank(
                        optText(o, "techName"), optText(o, "technologyName"), optText(o, "skillName"), optText(o, "name")));
                String level = GxrcCollector.stripHtml(firstNonBlank(
                        optText(o, "techLevel"), optText(o, "proficiencyName"), optText(o, "levelName"), optText(o, "masterDegree")));
                String months = GxrcCollector.stripHtml(optText(o, "monthUsed"));
                String detail = joinNonBlank(" · ", level, isNonBlank(months) ? months : "");
                if (isNonBlank(name)) {
                    lines.add(isNonBlank(detail) ? ("- " + name + "（" + detail + "）") : ("- " + name));
                }
            }
        }
        if (!lines.isEmpty()) {
            sb.append("## 专业技能\n").append(String.join("\n", lines)).append("\n\n");
        }
    }

    private static void appendLanguageSection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            Object raw = arr.opt(i);
            if (raw instanceof String s) {
                String clean = GxrcCollector.stripHtml(s);
                if (isNonBlank(clean)) lines.add("- " + clean);
            } else if (raw instanceof JSONObject o) {
                String name = GxrcCollector.stripHtml(firstNonBlank(
                        optText(o, "langName"), optText(o, "languageName"), optText(o, "name"), optText(o, "languageTypeName")));
                String level = GxrcCollector.stripHtml(firstNonBlank(
                        optText(o, "langLevel"), optText(o, "proficiencyName"), optText(o, "levelName")));
                String ls = GxrcCollector.stripHtml(optText(o, "lsLevel"));
                String rw = GxrcCollector.stripHtml(firstNonBlank(optText(o, "rwLevel"), optText(o, "readWriteLevel")));
                String detail = joinNonBlank(" · ", level,
                        isNonBlank(ls) ? "听说:" + ls : "",
                        isNonBlank(rw) ? "读写:" + rw : "");
                if (isNonBlank(name)) {
                    lines.add(isNonBlank(detail) ? ("- " + name + "（" + detail + "）") : ("- " + name));
                }
            }
        }
        if (!lines.isEmpty()) {
            sb.append("## 语言能力\n").append(String.join("\n", lines)).append("\n\n");
        }
    }

    private static void appendCertificateSection(StringBuilder sb, JSONArray arr) {
        if (arr == null || arr.isEmpty()) return;
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            Object raw = arr.opt(i);
            if (raw instanceof String s) {
                String clean = GxrcCollector.stripHtml(s);
                if (isNonBlank(clean)) lines.add("- " + clean);
            } else if (raw instanceof JSONObject o) {
                String name = GxrcCollector.stripHtml(firstNonBlank(
                        optText(o, "certName"), optText(o, "certificateName"), optText(o, "name")));
                String getTime = GxrcCollector.stripHtml(firstNonBlank(
                        optText(o, "getTime"), optText(o, "getDate"), optText(o, "issueDate")));
                String meta = joinNonBlank(" · ",
                        GxrcCollector.stripHtml(optText(o, "certTypeTitle")),
                        GxrcCollector.stripHtml(optText(o, "certTypeLevelName")),
                        GxrcCollector.stripHtml(optText(o, "organization")),
                        getTime);
                if (isNonBlank(name)) {
                    lines.add(isNonBlank(meta) ? ("- " + name + "（" + meta + "）") : ("- " + name));
                }
            }
        }
        if (!lines.isEmpty()) {
            sb.append("## 资格证书\n").append(String.join("\n", lines)).append("\n\n");
        }
    }

    private static void appendDescriptionSection(StringBuilder sb, Object rawDesc) {
        if (rawDesc == null || rawDesc == JSONObject.NULL) return;
        if (rawDesc instanceof JSONArray arr) {
            List<String> blocks = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                Object el = arr.opt(i);
                if (el instanceof String s) {
                    String clean = cleanMultiline(s);
                    if (isNonBlank(clean)) blocks.add(clean);
                } else if (el instanceof JSONObject o) {
                    String desName = GxrcCollector.stripHtml(firstNonBlank(optText(o, "desName"), optText(o, "title")));
                    String content = cleanMultiline(firstNonBlank(
                            optText(o, "desContent"), optText(o, "selfEvaluation"), optText(o, "description"), optText(o, "content")));
                    if (!isNonBlank(content)) continue;
                    blocks.add(isNonBlank(desName) ? ("- " + desName + "：" + content) : content);
                }
            }
            if (!blocks.isEmpty()) {
                sb.append("## 自我评价\n").append(String.join("\n", blocks)).append("\n\n");
            }
            return;
        }
        String text = null;
        if (rawDesc instanceof String s) {
            text = cleanMultiline(s);
        } else if (rawDesc instanceof JSONObject o) {
            text = cleanMultiline(firstNonBlank(
                    optText(o, "desContent"), optText(o, "selfEvaluation"), optText(o, "selfDescription"),
                    optText(o, "description"), optText(o, "content")));
        }
        if (isNonBlank(text)) {
            sb.append("## 自我评价\n").append(text).append("\n\n");
        }
    }

    private static void appendOtherAbilitySection(StringBuilder sb, JSONObject other) {
        if (other == null) return;
        List<String> lines = new ArrayList<>();
        String drive = GxrcCollector.stripHtml(optText(other, "drivingLicense"));
        String comp = GxrcCollector.stripHtml(optText(other, "computerLevel"));
        if (isNonBlank(drive)) lines.add("- 驾照：" + drive);
        if (isNonBlank(comp)) lines.add("- 电脑水平：" + comp);
        if (!lines.isEmpty()) {
            sb.append("## 其他技能\n").append(String.join("\n", lines)).append("\n\n");
        }
    }

    private static List<String> readKeywordNames(Object raw) {
        List<String> out = new ArrayList<>();
        if (!(raw instanceof JSONArray arr)) return out;
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            String val = "";
            if (el instanceof String s) {
                val = GxrcCollector.stripHtml(s);
            } else if (el instanceof JSONObject o) {
                val = GxrcCollector.stripHtml(firstNonBlank(optText(o, "keywordName"), optText(o, "name"), optText(o, "tagName")));
            }
            if (isNonBlank(val) && !out.contains(val)) out.add(val);
        }
        return out;
    }

    private static String formatWorkYearOverview(String raw) {
        String s = GxrcCollector.stripHtml(raw);
        if (!isNonBlank(s)) return "";
        if (s.matches("\\d{1,2}")) {
            return s + "年工作经验";
        }
        if (s.matches("\\d{1,2}\\s*(?:\\+|余|多)?\\s*年(?:以上)?")) {
            return s + "工作经验";
        }
        return s;
    }

    private static String sanitizeOverviewCity(String raw) {
        if (!isNonBlank(raw)) return "";
        String s = raw.trim();
        // 仅保留省/市/区县级地名，若含门牌/街道/社区等详细地址词则取前缀省市
        String[] parts = s.split("[\\s/·•,，-]+");
        List<String> kept = new ArrayList<>();
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            if (t.contains("路") || t.contains("街") || t.contains("号") || t.contains("栋") || t.contains("单元")
                    || t.contains("室") || t.contains("楼") || t.contains("村") || t.contains("社区") || t.contains("小区")) {
                break;
            }
            kept.add(t);
            if (kept.size() >= 2) break;
        }
        return String.join("·", kept);
    }

    private static String resolveHighestEducationDegree(JSONArray eduArr) {
        String best = "";
        int bestRank = 0;
        for (int i = 0; i < eduArr.length(); i++) {
            JSONObject e = eduArr.optJSONObject(i);
            if (e == null) continue;
            String deg = GxrcCollector.stripHtml(firstNonBlank(
                    optText(e, "education"), optText(e, "degreeName"), optText(e, "degree"),
                    GxrcDictionaries.degreeLabelByCode(e.opt("degreeId"))));
            int rank = degreeRank(deg);
            if (rank > bestRank) {
                bestRank = rank;
                best = deg;
            }
        }
        return best;
    }

    private static int degreeRank(String deg) {
        if (!isNonBlank(deg)) return 0;
        if (deg.contains("博士后")) return 8;
        if (deg.contains("博士")) return 7;
        if (deg.contains("硕士") || deg.contains("研究生")) return 6;
        if (deg.contains("本科") || deg.contains("学士")) return 5;
        if (deg.contains("大专") || deg.contains("专科")) return 4;
        if (deg.contains("中专")) return 3;
        if (deg.contains("高中")) return 2;
        if (deg.contains("初中")) return 1;
        return 0;
    }

    private static String normalizeDateRangeText(String raw) {
        String s = GxrcCollector.stripHtml(raw);
        if (!isNonBlank(s)) return "";
        return s.replaceAll("\\s*(?:至(?!今)|[~～—–]+)\\s*", " - ")
                .replaceAll("\\s+至今$", " - 至今")
                .replaceAll("-\\s*-", "-")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    // ==================== 内部工具 ====================

    private PlatformResumeFetchResult checkInterrupt(GxrcReadPage resp) {
        if (resp == null) return null;
        if (resp.statusCode() == 403 || resp.statusCode() == 429
                || GxrcReadPage.isRiskOrChallengePage(resp.finalUrl(), resp.title(), resp.body())) {
            if (platformRiskCooldown != null) {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
            }
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_RISK_PAUSED, "读取广西人才网在线简历时触发安全验证，已自动暂停保护账号");
        }
        if (resp.statusCode() == 401 || GxrcReadPage.isLoginUrl(resp.finalUrl())) {
            if (playwrightManager != null) playwrightManager.invalidateGxrcLogin();
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_GXRC,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "广西人才网登录态已失效，请重新登录");
        }
        return null;
    }

    private static JSONArray asJsonArray(Object raw) {
        if (raw instanceof JSONArray arr) return arr;
        if (raw instanceof JSONObject obj) {
            if (obj.opt("list") instanceof JSONArray a) return a;
            if (obj.opt("items") instanceof JSONArray a) return a;
        }
        return null;
    }

    private static List<String> readStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                String s = GxrcCollector.stripHtml(arr.optString(i, ""));
                if (isNonBlank(s) && !out.contains(s)) out.add(s);
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String p : s.split("[,，、;；]+")) {
                String clean = GxrcCollector.stripHtml(p);
                if (isNonBlank(clean) && !out.contains(clean)) out.add(clean);
            }
        }
        return out;
    }

    private static String formatDateRange(String start, String end) {
        String s = isNonBlank(start) ? start.trim() : "";
        String e = isNonBlank(end) ? end.trim() : "";
        if (s.isEmpty() && e.isEmpty()) return "";
        if (s.isEmpty()) return e;
        if (e.isEmpty()) return s + " - 至今";
        return s + " - " + e;
    }

    private static String cleanMultiline(String raw) {
        if (!isNonBlank(raw)) return "";
        String normalized = raw.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>", "\n")
                .replaceAll("<[^>]+>", "")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("\r\n", "\n")
                .replace('\r', '\n');
        return normalized.replaceAll("\n{3,}", "\n\n").trim();
    }

    private static String joinNonBlank(String sep, String... vals) {
        List<String> parts = new ArrayList<>();
        for (String v : vals) {
            if (isNonBlank(v)) parts.add(v.trim());
        }
        return String.join(sep, parts);
    }

    private static boolean isTruthyFlag(Object val) {
        if (val == null || val == JSONObject.NULL) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(val).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private static String firstPositiveNumeric(Object... vals) {
        for (Object v : vals) {
            if (v == null || v == JSONObject.NULL) continue;
            String s = String.valueOf(v).trim();
            if (s.matches("\\d+") && !s.matches("0+")) return s;
        }
        return null;
    }

    private static String optText(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return "";
        Object v = obj.opt(key);
        return v != null ? String.valueOf(v).trim() : "";
    }

    private static String safeUrl(Page page) {
        try { return page.url() != null ? page.url() : ""; } catch (Exception e) { return ""; }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return "";
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }
}
