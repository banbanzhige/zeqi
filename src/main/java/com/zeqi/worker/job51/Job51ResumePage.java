package com.zeqi.worker.job51;

import com.microsoft.playwright.Page;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.DetectedExpectation;
import com.zeqi.worker.utils.PlatformWebReadUtils;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 仅在 51job 简历正文页使用的只读后备方案。 */
final class Job51ResumePage {
    private Job51ResumePage() {}

    private static final List<String> CONTAINERS = List.of(
            "[class*='resume-detail']", "[class*='resume-content']", "[class*='resume-box']",
            "[class*='resume-main']", ".resume_box", "#resume_body", ".box_r", "[class*='resume']",
            "main", "#app", "#root");

    static boolean isResumePage(Page page) {
        String path = PlatformWebReadUtils.platformPath(PlatformWebReadUtils.safePageUrl(page), "51job.com");
        return path.startsWith("/resume/") || path.startsWith("/pc/my/resume") || path.startsWith("/pc/resume/");
    }

    static String readText(Page page) {
        if (!isResumePage(page) || PlatformWebReadUtils.isPageNotFound(page)) return null;
        String text = PlatformWebReadUtils.extractResumeDomText(page, CONTAINERS, "51job在线简历");
        if (text != null) return text;

        // 应届生可能没有任何工作日期或岗位职责。需要同时看见实质性的个人优势和完整的求职卡片。
        List<DetectedExpectation> intentions = readIntentions(page);
        if (intentions.isEmpty()) return null;
        String advantage = section(page, "个人优势");
        if (PlatformWebReadUtils.countEffectiveChars(advantage) < 45) return null;
        List<String> labels = intentions.stream().map(item -> "- " + item.expectLabel()).toList();
        return PlatformWebReadUtils.buildResumeMarkdown("51job在线简历", null, advantage, labels,
                List.of(), List.of(), List.of(), List.of());
    }

    // 从可见标题向上寻找最近的正文区。不能跨越其他栏目，也不能把侧栏目录、推荐区或示例当成简历。
    private static String section(Page page, String heading) {
        try {
            Object raw = page.evaluate("""
                    heading => {
                      const excluded = 'nav,aside,header,footer,[hidden],[aria-hidden=true],[class*="sidebar"],[class*="recommend"],[class*="example"],[class*="popup"],[class*="modal"]';
                      const headings = /^(基本信息|个人优势|求职意向|技能经验|工作经历|项目经历|教育经历|在校荣誉.职务|语言能力|个人作品|专业技能|资格证书|附件管理|简历设置|推荐职位|为你推荐)$/;
                      for (const el of document.querySelectorAll('h1,h2,h3,h4,div,span,b,strong,p,dt,label')) {
                        if (el.childElementCount > 2 || el.closest(excluded) || !el.getClientRects().length) continue;
                        if (el.innerText?.trim() !== heading) continue;
                        let box = el;
                        for (let i=0; i<5 && (box=box.parentElement) && box!==document.body; i++) {
                          const lines = box.innerText.split(/[\\n\\t]+/).map(s=>s.trim()).filter(Boolean);
                          const start = lines.indexOf(heading);
                          if (start < 0 || lines.length > 320) break;
                          const content = [];
                          for (const line of lines.slice(start + 1)) {
                            if (headings.test(line) || /^(?:简历目录|猜你喜欢|相关推荐|推荐岗位|求职意向示例|更多职位)/.test(line)) break;
                            if (!/^(编辑|添加|修改|删除|必填)$/.test(line)) content.push(line);
                          }
                          if (content.length && content.join('').length >= 8) return content.join('\\n').slice(0,6000);
                        }
                      }
                      return '';
                    }
                    """, heading);
            return raw instanceof String s ? s : "";
        } catch (com.microsoft.playwright.PlaywrightException ignored) {
            return "";
        }
    }

    private static final Pattern REPEATED_FUNCTION = Pattern.compile("^(.+?)[（(]([^()（）]{2,28})[)）]$");
    private static final Pattern CARD = Pattern.compile(
            "(?m)^\\h*([^\\r\\n]{2,35}?)\\s*(?:全职|兼职|实习)\\s*"
            + "(面议|\\d+(?:\\.\\d+)?\\s*[千万元kK]?\\s*[-~至—]\\s*\\d+(?:\\.\\d+)?\\s*[千万元kK]?"
            + "(?:\\s*[×xX·*]\\s*\\d+\\s*薪)?)\\s+"
            + "([\\p{IsHan}]{2,12}(?:\\h*[,，、]\\h*[\\p{IsHan}]{2,12})*)(?=\\s|$)");

    static List<DetectedExpectation> readIntentions(Page page) {
        return parseCards(section(page, "求职意向"));
    }

    static List<DetectedExpectation> parseCards(String section) {
        Map<String, DetectedExpectation> found = new LinkedHashMap<>();
        Matcher matcher = CARD.matcher(section.replace('\u3000', ' ').replace('\u00a0', ' '));
        while (matcher.find() && found.size() < 6) {
            String title = matcher.group(1).trim();
            if (title.matches(".*(?:求职意向|请选择|添加|示例|推荐职位).*")) continue;
            // 卡片会在自填名称后重复标准职能。保留完整展示名，按首页的标准职能匹配已有方向。
            Matcher repeated = REPEATED_FUNCTION.matcher(title);
            String position = repeated.matches() && repeated.group(1).trim().endsWith(repeated.group(2))
                    ? repeated.group(2) : title;
            String salary = matcher.group(2);
            String areas = matcher.group(3);
            String city = Job51ResumeFields.primaryCity(areas);
            int[] range = Job51ResumeFields.salaryRange(salary);
            String id = "job51:" + position + "@" + city;
            found.putIfAbsent(id, new DetectedExpectation(id, PlatformWebReadUtils.buildExpectLabel(title, areas, salary),
                    position, null, city, null, salary, range == null ? null : range[0], range == null ? null : range[1]));
        }
        return List.copyOf(found.values());
    }
}
