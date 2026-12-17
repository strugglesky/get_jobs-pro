package com.getjobs.worker.liepin;

import com.getjobs.worker.utils.PlaywrightUtil;
import com.getjobs.worker.utils.Bot;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.Platform;
import com.getjobs.worker.utils.JobDescriptionReader;
import com.getjobs.worker.dto.DeliveryNotification;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.application.service.LiepinService;
import com.getjobs.application.service.DeliveryFilterService;
import com.getjobs.application.entity.LiepinEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

// 移除保存页面源码相关的导入
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.function.Supplier;

import static com.getjobs.worker.liepin.Locators.*;


/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 */
@Slf4j
@Component
@Scope("prototype")
public class Liepin {
    static {
        // 在类加载时就设置日志文件名，确保Logger初始化时能获取到正确的属性
        System.setProperty("log.name", "liepin");
    }

    private static final int DEFAULT_MAX_PAGES = 50;
    private final List<String> resultList = new ArrayList<>();
    private final List<LiepinEntity> lastApiEntities = new ArrayList<>();
    private boolean emptySearchResult;
    private boolean monitoringRegistered = false;
    @Setter
    private LiepinConfig config;
    @Getter
    private Date startDate;
    @Setter
    private Page page;
    @Autowired
    private LiepinService liepinService;
    @Autowired
    private Bot bot;
    @Autowired
    private DeliveryFilterService deliveryFilterService;
    private DeliveryFilterService.DeliveryFilter deliveryFilter;

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    public void prepare() {
        this.startDate = new Date();
        this.resultList.clear();
        this.deliveryFilter = deliveryFilterService == null ? DeliveryFilterService.empty() : deliveryFilterService.snapshot();

        // 监控猎聘接口请求与返回，输出被拦截的URL（精确匹配PC搜索相关接口）
        if (page != null && !monitoringRegistered) {
            // 请求拦截日志（仅搜索岗位接口）
            page.onRequest(req -> {
                try {
                    String url = req.url();
                    if (url != null && url.contains("com.liepin.searchfront4c.pc-search-job")
                            && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init")) {
                        // log.info("[拦截][请求] {}", url);
                    }
                } catch (Exception ignored) {}
            });
            page.onResponse((Response response) -> {
                try {
                    String url = response.url();
                    if (url != null && response.status() == 200 &&
                            url.contains("com.liepin.searchfront4c.pc-search-job") &&
                            !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init")) {
                        log.info("[拦截][响应] {}", url);
                        String contentType = null;
                        try { contentType = response.headers().get("content-type"); } catch (Exception ignored) {}
                        if (contentType == null || contentType.contains("application/json")) {
                            String text = response.text();
                            if (text != null && !text.isEmpty()) {
                                // 尝试解析，若结构不符合则在方法内直接返回
                                parseAndPersistLiepinData(text);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.warn("监控猎聘接口响应时发生错误: {}", e.getMessage());
                }
            });
            monitoringRegistered = true;
        }
    }

    public int execute() {
        if (page == null) {
            throw new IllegalStateException("Liepin.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Liepin.config 未设置");
        }

        // 在开始执行前确保已注册接口监听
        prepare();

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.warn("未配置关键词，执行结束");
            return 0;
        }

        for (String keyword : keywords) {
            if (shouldStop()) {
                info("收到停止指令，提前结束关键词循环");
                break;
            }
            submit(keyword);
        }
        return resultList.size();
    }

    // ========== 解析接口JSON并保存到数据库 ==========
    private void parseAndPersistLiepinData(String json) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            // 兼容两种结构：data.data.jobCardList 或 data.jobCardList
            JsonNode cardList = root.path("data").path("data").path("jobCardList");
            if (!cardList.isArray()) {
                cardList = root.path("data").path("jobCardList");
            }
            if (!cardList.isArray()) {
                return;
            }
            emptySearchResult = cardList.isEmpty();
            lastApiEntities.clear();
            for (JsonNode item : cardList) {
                JsonNode job = item.path("job");
                JsonNode comp = item.path("comp");
                JsonNode recruiter = item.path("recruiter");

                Long jobId = readLong(job.path("jobId"));
                if (jobId == null) {
                    continue;
                }

                LiepinEntity entity = new LiepinEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(readText(job.path("title")));
                entity.setJobLink(readText(job.path("link")));
                entity.setJobSalaryText(readText(job.path("salary")));
                entity.setJobArea(readText(job.path("dq")));
                entity.setJobEduReq(readText(job.path("requireEduLevel")));
                entity.setJobExpReq(readText(job.path("requireWorkYears")));
                entity.setJobPublishTime(readText(job.path("refreshTime")));

                entity.setCompId(readLong(comp.path("compId")));
                entity.setCompName(readText(comp.path("compName")));
                entity.setCompIndustry(readText(comp.path("compIndustry")));
                entity.setCompScale(readText(comp.path("compScale")));

                entity.setHrId(readText(recruiter.path("recruiterId")));
                entity.setHrName(readText(recruiter.path("recruiterName")));
                entity.setHrTitle(readText(recruiter.path("recruiterTitle")));
                entity.setHrImId(readText(recruiter.path("imId")));

                // 缓存到内存供页面投递显示使用（避免从页面读取文本）
                lastApiEntities.add(entity);
            }
            // 批量持久化：仅不存在时插入，默认 delivered=0
            try {
                liepinService.insertSnapshotsIfNotExistsBatch(lastApiEntities);
            } catch (Exception e) {
                log.warn("批量保存猎聘岗位数据失败: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.warn("解析猎聘JSON失败: {}", e.getMessage());
        }
    }

    private String readText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText();
        return (v == null || v.isEmpty()) ? null : v;
    }

    private Long readLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) {
                long v = node.asLong();
                return v == 0 ? null : v;
            }
            if (node.isTextual()) {
                String t = node.asText();
                if (t == null || t.isEmpty()) return null;
                long v = Long.parseLong(t.trim());
                return v == 0 ? null : v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String safeText(String s) {
        if (s == null) return null;
        return s.replaceAll("\n", " ").replaceAll("【 ", "[").replaceAll(" 】", "]");
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void info(String msg) {
        if (progressCallback != null) {
            progressCallback.onProgress(msg, null, null);
        } else {
            log.info(msg);
        }
    }

    private void submit(String keyword) {
        // 清洗关键词：去掉前后引号与多余空白
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        lastApiEntities.clear();
        emptySearchResult = false;
        page.navigate(getSearchUrl() + "&key=" + cleanKeyword);

        Locator jobCards = page.locator(JOB_CARDS);
        Locator paginationBox = page.locator(PAGINATION_BOX).first();
        int maxPages = DEFAULT_MAX_PAGES;
        for (int pageNumber = 1; pageNumber <= maxPages; pageNumber++) {
            try {
                // 尝试关闭订阅弹窗
                Locator closeBtn = page.locator(SUBSCRIBE_CLOSE_BTN);
                if (closeBtn.count() > 0) {
                    closeBtn.click();
                }
            } catch (Exception ignored) {
            }

            try {
                page.waitForCondition(() -> shouldStop() || emptySearchResult || jobCards.count() > 0,
                        new Page.WaitForConditionOptions().setTimeout(15000));
            } catch (TimeoutError e) {
                throw new IllegalStateException(String.format(
                        "猎聘【%s】第 %d 页搜索结果加载超时，请检查页面是否已登录、是否出现验证提示或网络异常。",
                        cleanKeyword, pageNumber), e);
            }
            if (shouldStop()) {
                info("收到停止指令，结束分页循环");
                return;
            }
            // 接口响应在卡片渲染前就已到达并被 onResponse 处理，这里不能再等 30 秒默认超时，
            // 否则每页白白卡住半分钟。lastApiEntities 为空时才短暂等一下。
            if (!emptySearchResult && lastApiEntities.isEmpty()) {
                try {
                    page.waitForResponse(r -> {
                        String url = r.url();
                        return r.status() == 200 && url != null
                                && url.contains("com.liepin.searchfront4c.pc-search-job")
                                && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init");
                    }, new Page.WaitForResponseOptions().setTimeout(3000), () -> {});
                } catch (TimeoutError ignored) {
                }
            }
            if (emptySearchResult) {
                info(String.format("猎聘【%s】第 %d 页没有匹配岗位", cleanKeyword, pageNumber));
                return;
            }

            info(String.format("正在投递【%s】第【%d】页...", cleanKeyword, pageNumber));
            submitJob();
            if (shouldStop()) {
                return;
            }
            info(String.format("已处理第【%d】页的岗位", pageNumber));

            if (pageNumber == 1) {
                maxPages = readMaxPages(paginationBox.locator("li"));
            }
            Locator nextLi = paginationBox.locator(NEXT_PAGE).first();
            if (pageNumber >= maxPages || nextLi.count() == 0 || nextLi.isDisabled()) {
                break;
            }
            Locator button = nextLi.locator("button.ant-pagination-item-link").first();
            Locator nextControl = button.count() > 0 ? button : nextLi;
            if (nextControl.isDisabled()) {
                break;
            }
            lastApiEntities.clear();
            emptySearchResult = false;
            nextControl.click();
        }
        info(String.format("【%s】关键词投递完成！", cleanKeyword));
    }

    private String getSearchUrl() {
        String baseUrl = "https://www.liepin.com/zhaopin/?";
        StringBuilder sb = new StringBuilder(baseUrl);
        // 直接拼接参数，参数为空则忽略
        if (config.getCityCode() != null && !config.getCityCode().isEmpty()) {
            sb.append("city=").append(config.getCityCode()).append("&");
            sb.append("dq=").append(config.getCityCode()).append("&");
        }
        if (config.getSalary() != null && !config.getSalary().isEmpty()) {
            sb.append("salary=").append(config.getSalary()).append("&");
        }
        sb.append("currentPage=0");
        return sb.toString();
    }

    private int readMaxPages(Locator lis) {
        try {
            int count = lis.count();
            if (count >= 2) {
                String pageText = lis.nth(count - 2).textContent();
                int page = Integer.parseInt(pageText);
                if (page > 1) {
                    return page;
                }
            }
        } catch (Exception ignored) {
        }
        return DEFAULT_MAX_PAGES;
    }

    private void submitJob() {
        // 获取hr数量
        Locator jobCards = page.locator(JOB_CARDS);
        int count = jobCards.count();
        foundJobs(count);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (shouldStop()) {
                info("收到停止指令，结束卡片遍历");
                return;
            }
            // 获取当前岗位卡片（用于后续操作与缺省展示）
            Locator currentJobCard = page.locator(JOB_CARDS).nth(i);
            // 只按当前卡片的岗位标识关联接口快照，接口顺序和页面顺序可能不同。
            CardJob cardJob = readCardJob(currentJobCard);
            Long jobIdForUpdate = cardJob.id();
            Job notificationJob = cardJob.job();
            String jobName = notificationJob.getJobName();
            String companyName = notificationJob.getCompanyName();
            String salary = notificationJob.getSalary();
            String recruiterName = notificationJob.getRecruiter();
            String jobLink = notificationJob.getHref();

            DeliveryFilterService.Decision filterDecision = deliveryFilter().evaluateWithContent(jobName,
                    () -> JobDescriptionReader.read(page, Platform.LIEPIN, jobLink));
            if (!filterDecision.accepted()) {
                activity("filtered", companyName, jobName, jobLink, filterDecision.reason());
                log.info("被过滤：投递筛选 | 公司：{} | 岗位：{} | 原因：{}", companyName, jobName, filterDecision.reason());
                continue;
            }
            activity("matched", companyName, jobName, jobLink, "通过岗位名称与工作内容筛选");
            if (shouldStop()) return;
            
            try {
                // 使用JavaScript滚动到卡片位置，更稳定
                try {
                    // 先滚动到卡片位置
                    page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1); // 等待滚动完成
                    
                    // 再次确保元素在视窗中
                    page.evaluate("(element) => { const rect = element.getBoundingClientRect(); if (rect.top < 0 || rect.bottom > window.innerHeight) { element.scrollIntoView({behavior: 'instant', block: 'center'}); } }", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1);
                } catch (Exception scrollError) {
                    log.warn("JavaScript滚动失败，尝试页面滚动: {}", scrollError.getMessage());
                    // 备用方案：滚动页面到大概位置
                    page.evaluate("window.scrollBy(0, " + (i * 200) + ")");
                    // PlaywrightUtil.sleep(1);
                }
                
                // 查找HR区域 - 尝试多种可能的HR标签选择器
                Locator hrArea = null;
                String[] hrSelectors = {
                    ".recruiter-info-box",  // 根据页面源码，这是主要的HR区域类名
                    ".recruiter-info, .hr-info, .contact-info",
                    "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                    ".job-card-footer, .card-footer",
                    ".job-bottom, .bottom-info"
                };
                
                for (String selector : hrSelectors) {
                    Locator tempHrArea = currentJobCard.locator(selector);
                    if (tempHrArea.count() > 0) {
                        hrArea = tempHrArea.first();
                        log.debug("找到HR区域，使用选择器: {}", selector);
                        break;
                    }
                }
                
                // 如果找不到特定的HR区域，使用整个卡片
                if (hrArea == null) {
                    log.debug("未找到特定HR区域，使用整个岗位卡片");
                    hrArea = currentJobCard;
                }
                
                // 鼠标悬停到HR区域，触发按钮显示 - 简化悬停逻辑
                boolean hoverSuccess = false;
                int hoverRetries = 3;
                for (int retry = 0; retry < hoverRetries; retry++) {
                    try {
                        // 检查HR区域是否可见，如果不可见则跳过悬停
                        if (!hrArea.isVisible()) {
                            log.debug("HR区域不可见，跳过悬停操作");
                            hoverSuccess = true; // 设为成功，继续后续流程
                            break;
                        }
                        
                        // 直接悬停，不再进行复杂的微调
                        hrArea.hover(new Locator.HoverOptions().setTimeout(5000));
                        hoverSuccess = true;
                        break;
                    } catch (Exception hoverError) {
                        log.warn("第{}次悬停失败: {}", retry + 1, hoverError.getMessage());
                        if (retry < hoverRetries - 1) {
                            // 重试前重新滚动确保元素可见
                            try {
                                page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                                Thread.sleep(500); // 等待滚动完成
                            } catch (Exception e) {
                                log.warn("重试前滚动失败: {}", e.getMessage());
                            }
                        }
                    }
                }
                
                if (!hoverSuccess) {
                    log.warn("悬停操作失败，但继续查找按钮");
                    // 不再跳过，而是继续查找按钮，因为有些按钮可能不需要悬停就能显示
                }
                
                // PlaywrightUtil.sleep(1); // 等待按钮显示
                
                // 获取hr名字
                // 已从接口获取 HR 名字，无需再从页面读
                
            } catch (Exception e) {
                log.error("处理岗位卡片失败: {}", e.getMessage());
                continue;
            }
            
            // 查找聊一聊按钮
            Locator button = null;
            String buttonText = "";
            try {
                // 在当前岗位卡片中查找按钮，尝试多种选择器
                
                String[] buttonSelectors = {
                    "button.ant-btn.ant-btn-primary.ant-btn-round",
                    "button.ant-btn.ant-btn-round.ant-btn-primary", 
                    "button[class*='ant-btn'][class*='primary']",
                    "button[class*='ant-btn'][class*='round']",
                    "button[class*='chat'], button[class*='talk']",
                    ".chat-btn, .talk-btn, .contact-btn",
                    "button:has-text('聊一聊')",
                    "button" // 最后尝试所有按钮
                };
                
                for (String selector : buttonSelectors) {
                    try {
                        Locator tempButtons = currentJobCard.locator(selector);
                        int buttonCount = tempButtons.count();
                        log.debug("选择器 '{}' 找到 {} 个按钮", selector, buttonCount);
                        
                        for (int j = 0; j < buttonCount; j++) {
                            Locator tempButton = tempButtons.nth(j);
                            try {
                                if (tempButton.isVisible()) {
                                    String text = tempButton.textContent();
                                    log.debug("按钮文本: '{}'", text);
                                    if (text != null && !text.trim().isEmpty()) {
                                        button = tempButton;
                                        buttonText = text.trim();
                                        // 只关注"聊一聊"按钮
                                        if (text.contains("聊一聊")) {
                                            log.debug("找到目标按钮: '{}'", text);
                                            break;
                                        }
                                    }
                                }
                            } catch (Exception ignore) {
                                log.debug("获取按钮文本失败: {}", ignore.getMessage());
                            }
                        }
                        
                        if (button != null && buttonText.contains("聊一聊")) {
                            break;
                        }
                    } catch (Exception e) {
                        log.debug("选择器 '{}' 查找失败: {}", selector, e.getMessage());
                    }
                }
                
            } catch (Exception e) {
                log.error("查找按钮失败: {}", e.getMessage());
                // 不再保存页面源码
                continue;
            }
            
            // 通知、进度和数据库状态均使用点击前从当前卡片取得的同一份岗位快照。
            if (button != null && buttonText.contains("聊一聊")) {
                boolean clicked = false;
                try {
                    // 在点击按钮前进行鼠标微调，先向右移动2像素，再向左移动2像素
                    try {
                        var boundingBox = button.boundingBox();
                        if (boundingBox != null) {
                            double centerX = boundingBox.x + boundingBox.width / 2;
                            double centerY = boundingBox.y + boundingBox.height / 2;
                            
                            // 先移动到按钮中心
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            // 向右移动2像素
                            page.mouse().move(centerX + 2, centerY);
                            Thread.sleep(50);
                            
                            // 向左移动2像素（回到中心再向左2像素）
                            page.mouse().move(centerX - 2, centerY);
                            Thread.sleep(50);
                            
                            // 回到中心位置
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            log.debug("完成鼠标微调，准备点击按钮");
                        }
                    } catch (Exception moveError) {
                        log.warn("鼠标微调失败，直接点击按钮: {}", moveError.getMessage());
                    }
                    
                    activity("delivering", companyName, jobName, notificationJob.getHref(), "正在发起沟通");
                    button.click();
                    clicked = true;
                    notifyDelivery(DeliveryNotification.of(Platform.LIEPIN, notificationJob,
                            DeliveryNotification.Status.SUBMITTED, "已点击聊一聊，平台自动打招呼的送达结果未确认"));
                    // PlaywrightUtil.sleep(1); // 等待点击响应
                    
                    // 猎聘会自动发送打招呼语，所以我们只需要关闭聊天窗口
                    try {
                        // 等待聊天界面加载
                        page.waitForSelector(CHAT_HEADER, new Page.WaitForSelectorOptions().setTimeout(3000));
                        
                        // 直接关闭聊天窗口
                        Locator close = page.locator(CHAT_CLOSE);
                        if (close.count() > 0) {
                            PlaywrightUtil.sleep(1);
                            close.click();
                        }
                        
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        // 点击成功后标记为已投递
                        if (jobIdForUpdate != null) {
                            liepinService.markDelivered(jobIdForUpdate);
                        }
                        
                    } catch (Exception e) {
                        log.warn("关闭聊天窗口失败，但投递可能已成功: {}", e.getMessage());
                        // 即使关闭失败，也认为投递成功
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        if (jobIdForUpdate != null) {
                            liepinService.markDelivered(jobIdForUpdate);
                        }
                    }
                    
                } catch (Exception e) {
                    log.error("点击按钮失败: {}", e.getMessage());
                    if (!clicked) {
                        notifyDelivery(DeliveryNotification.of(Platform.LIEPIN, notificationJob,
                                DeliveryNotification.Status.UNCONFIRMED, "发起沟通操作异常，请到平台核实（" + e.getClass().getSimpleName() + "）"));
                    }
                }
            } else {
                activity("skipped", companyName, jobName, jobLink != null ? jobLink : jobIdForUpdate == null ? null
                        : "https://www.liepin.com/job/" + jobIdForUpdate + ".shtml",
                        buttonText.contains("继续聊") ? "岗位已有沟通记录，未重复投递" : "未找到聊一聊按钮");
                // 如果按钮是“继续聊”，视为已投递
                if (button != null && buttonText.contains("继续聊") && jobIdForUpdate != null) {
                    liepinService.markDelivered(jobIdForUpdate);
                }
                if (button != null) {
                    log.debug("跳过岗位（按钮文本不匹配）: 【{}】的【{}·{}】岗位，按钮文本: '{}'", companyName, jobName, salary, buttonText);
                } else {
                    // 不再保存页面源码
                }
            }
        }
    }

    private record CardJob(Long id, Job job) {}

    private CardJob readCardJob(Locator card) {
        String link = null;
        try {
            Locator anchor = card.locator("a[href*='/job/']");
            if (anchor.count() > 0) {
                link = DeliveryNotification.normalizeLink(Platform.LIEPIN, anchor.first().getAttribute("href"));
            }
        } catch (RuntimeException ignored) {}
        Long linkId = jobIdFromLink(link);
        Long id = extractJobIdFromCard(card);
        if (id == null) id = linkId;
        // 不接受其他岗位或其他网站的链接；有岗位 ID 时可以构造规范详情地址。
        if (id == null || !id.equals(linkId)) {
            link = id == null ? null : "https://www.liepin.com/job/" + id + ".shtml";
        }
        LiepinEntity snapshot = null;
        if (id != null) {
            for (LiepinEntity candidate : lastApiEntities) {
                if (id.equals(candidate.getJobId())) {
                    snapshot = candidate;
                    break;
                }
            }
        }
        Job job = new Job();
        job.setHref(link);
        job.setJobName(cardText(card, ".job-title, [class*='job-title'], [class*='jobTitle']",
                snapshot == null ? null : snapshot.getJobTitle()));
        job.setCompanyName(cardText(card, ".company-name, [class*='company-name'], [class*='companyName'], a[href*='/company/']",
                snapshot == null ? null : snapshot.getCompName()));
        job.setSalary(cardText(card, ".job-salary, [class*='job-salary'], [class*='jobSalary']",
                snapshot == null ? null : snapshot.getJobSalaryText()));
        job.setJobArea(cardText(card, ".job-dq-box, .job-area, [class*='job-area'], [class*='jobArea']",
                snapshot == null ? null : snapshot.getJobArea()));
        job.setRecruiter(snapshot == null ? null : snapshot.getHrName());
        return new CardJob(id, job);
    }

    private String cardText(Locator card, String selector, String fallback) {
        try {
            Locator field = card.locator(selector);
            if (field.count() > 0) {
                String text = safeText(field.first().innerText(new Locator.InnerTextOptions().setTimeout(1500)));
                if (text != null) return text;
            }
        } catch (RuntimeException ignored) {}
        return safeText(fallback);
    }

    private Long jobIdFromLink(String link) {
        if (link == null) return null;
        try {
            java.net.URI address = java.net.URI.create(link);
            String host = address.getHost();
            if (host == null || !(host.equalsIgnoreCase("liepin.com")
                    || host.toLowerCase(java.util.Locale.ROOT).endsWith(".liepin.com"))) return null;
            var match = java.util.regex.Pattern.compile("^/job/(\\d+)\\.shtml$").matcher(address.getPath());
            return match.matches() ? Long.valueOf(match.group(1)) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // 从岗位卡片的 data 属性中提取 jobId（兼容 lastApiEntities 缺失场景）
    private Long extractJobIdFromCard(Locator card) {
        try {
            // 新版页面：jobId 在"聊一聊"容器的 data-tlg-ext 里（%7B%22jobId%22%3A%22...）
            Locator chatBox = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
            if (chatBox.count() > 0) {
                String chatExt = chatBox.first().getAttribute("data-tlg-ext");
                if (chatExt != null && !chatExt.isEmpty()) {
                    String decoded = java.net.URLDecoder.decode(chatExt, java.nio.charset.StandardCharsets.UTF_8);
                    String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded).path("jobId").asText(null);
                    if (id != null && !id.isEmpty()) {
                        return Long.parseLong(id);
                    }
                }
            }
        } catch (Exception ignore) {}
        try {
            String ext = card.getAttribute("data-tlg-ext");
            if (ext != null && !ext.isEmpty()) {
                try {
                    String decoded = java.net.URLDecoder.decode(ext, java.nio.charset.StandardCharsets.UTF_8);
                    com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded);
                    String jobIdStr = node.path("jobId").asText(null);
                    if (jobIdStr != null && !jobIdStr.isEmpty()) {
                        return Long.parseLong(jobIdStr);
                    }
                } catch (Exception ignore) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\\\\"jobId\\\\\":\\\\\"(\\d+)\\\\\"").matcher(ext);
                    if (m.find()) {
                        return Long.parseLong(m.group(1));
                    }
                }
            }
            String scm = card.getAttribute("data-tlg-scm");
            if (scm != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("jobId=(\\d+)").matcher(scm);
                if (m.find()) {
                    return Long.parseLong(m.group(1));
                }
            }
        } catch (Exception ignore) {}
        return null;
    }
    @Setter
    private java.util.function.Consumer<JobProgressMessage> activityCallback;

    private void activity(String type, String company, String title, String link, String detail) {
        if (activityCallback != null) activityCallback.accept(JobProgressMessage.activity("liepin", type, company, title, link, detail));
    }

    private void foundJobs(int count) {
        if (activityCallback != null) activityCallback.accept(JobProgressMessage.found("liepin", count));
    }

    @Setter
    private java.util.function.Consumer<DeliveryNotification> deliveryCallback;

    private void notifyDelivery(DeliveryNotification notification) {
        if (deliveryCallback != null) deliveryCallback.accept(notification);
        bot.notifyDelivery(notification);
    }

    private DeliveryFilterService.DeliveryFilter deliveryFilter() {
        if (deliveryFilter == null) {
            deliveryFilter = deliveryFilterService == null ? DeliveryFilterService.empty() : deliveryFilterService.snapshot();
        }
        return deliveryFilter;
    }
}
