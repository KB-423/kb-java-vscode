package dev.kblang.semantic;

import org.eclipse.lsp4j.FormattingOptions;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IdeaJavaFormatterTest {

    private static final FormattingOptions LSP_4_SPACES = new FormattingOptions(4, true);

    @Test
    void defaultStyleIsIdeaAndProducesZeroDiffOnIdeaFormattedFile() {
        assertEquals("idea", JavaCodeFormatter.FormatSettings.defaults().style());
        assertTrue(JavaCodeFormatter.FormatSettings.defaults().fixImports());

        String ideaFormatted = """
                package com.example.service;

                import com.example.model.User;
                import org.springframework.stereotype.Service;

                import javax.sql.DataSource;
                import java.util.Collections;
                import java.util.List;
                import java.util.Map;

                import static java.util.Collections.emptyList;

                /**
                 * 用户业务服务实现类
                 * 支持超长说明文字不强制换行，保留开发者原有排版结构，避免从 IntelliJ IDEA 切换后产生大量格式化差异。
                 *
                 * @author dev
                 */
                @Service
                public class UserService {

                    private final DataSource dataSource;
                    private User currentUser;
                    private static final int[] DEFAULT_PORTS = new int[]{8080, 8443};
                    private static final String LONG_SQL = "SELECT id, username, department_name, region_code, status FROM sys_user WHERE deleted = 0 AND status = 1 ORDER BY create_time DESC";


                    public UserService(DataSource dataSource) {
                        this.dataSource = dataSource;
                    }

                    public UserService() {}

                    public <T extends Comparable<T>> List<Map<String, List<T>>> process(
                            List<T> items,
                            boolean active,
                            int limit
                    ) {
                        if (items == null || items.isEmpty()) {
                            return emptyList();
                        }
                        int count = 0;
                        for (int i = 0; i < limit && i < items.size(); i++) {
                            if (i > 0 && count < limit) {
                                count++;
                            }
                        }
                        int shifted = count >> 1;
                        int neg = -1;
                        boolean ok = !active ? (shifted >= 0) : (neg < 0);
                //        System.out.println("commented out at column 0");
                        List<String> mapped = items.stream()
                                .filter(item -> item != null)
                                .map(item -> {
                                    String label = item.toString();
                                    return label.trim();
                                })
                                .toList();
                        mapped.forEach(s -> { System.out.println(s); });

                        switch (limit) {
                            case 0:
                            case 1:
                                break;
                            default:
                                System.out.println(ok ? "yes" : "no");
                                break;
                        }

                        String json = \"\"\"
                                {
                                    "key": "value",
                                    "keep":   "verbatim"
                                }
                                \"\"\";
                        for (String s : mapped) {
                            if (s.equals(json)) {
                                return Collections.emptyList();
                            }
                        }
                        return Collections.emptyList();
                    }
                }
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                ideaFormatted, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        if (!edits.isEmpty()) {
            assertEquals(ideaFormatted, JavaCodeFormatter.applyEdits(ideaFormatted, edits),
                    "IDEA-formatted file should produce ZERO diff under default IDEA style");
        }
    }

    @Test
    void formatsMessyCodeIntoIdeaStyleAndOrganizesImports() {
        String messy = """
                package demo;
                import static java.util.Collections.emptyList;
                import java.util.Map;
                import java.util.List;
                import com.acme.Foo;
                public class Demo{void f(int a,int b){int c=a+b;if(a<b&&c>0){List<String> x=emptyList();Foo y=null;}}}
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                messy, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        assertFalse(edits.isEmpty());
        String out = JavaCodeFormatter.applyEdits(messy, edits);

        String expected = """
                package demo;

                import com.acme.Foo;

                import java.util.List;

                import static java.util.Collections.emptyList;

                public class Demo {
                    void f(int a, int b) {
                        int c = a + b;
                        if (a < b && c > 0) {
                            List<String> x = emptyList();
                            Foo y = null;
                        }
                    }
                }
                """;
        assertEquals(expected, out);
    }

    @Test
    void rangeFormatOnlyTouchesSelectedLines() {
        String src = """
                package demo;

                public class RangeDemo {
                    int a=1+2;
                    int b=3+4;
                    int c=5+6;
                }
                """;

        // Format only line 4 (`    int b=3+4;`)
        Range line4 = new Range(new Position(4, 0), new Position(4, 14));
        List<TextEdit> edits = JavaCodeFormatter.rangeFormat(
                src, line4, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        assertFalse(edits.isEmpty());
        assertEquals(1, edits.size(), "Range format of 1 line should emit a single granular edit");
        assertEquals(4, edits.get(0).getRange().getStart().getLine(), "Edit must only touch line 4");
        assertEquals(4, edits.get(0).getRange().getEnd().getLine(), "Edit must only touch line 4");
        String out = JavaCodeFormatter.applyEdits(src, edits);
        assertTrue(out.contains("    int a=1+2;"), "Line outside selection must stay untouched:\n" + out);
        assertTrue(out.contains("    int b = 3 + 4;"), "Selected line should be formatted:\n" + out);
        assertTrue(out.contains("    int c=5+6;"), "Line outside selection must stay untouched:\n" + out);
    }

    @Test
    void multilineRecordAndNestedRecordMatchIdeaAlignmentAndBodyIndent() {
        String ideaFormatted = """
                package com.sgit.core.approvaltodo.domain.vo;

                import com.fasterxml.jackson.annotation.JsonFormat;
                import com.fasterxml.jackson.annotation.JsonProperty;

                import java.time.LocalDateTime;
                import java.util.List;

                public record ApprovalTodoSummaryVO(Counts open, Counts close, Counts change, List<Message> messages,
                                                    Long settlementCount) {

                    @JsonProperty("total")
                    public long total() {
                        // settlementCount 在部门无 ISC 编码时为 null（无法统计），按 0 参与汇总
                        return open.total() + close.total() + change.total() + (settlementCount == null ? 0 : settlementCount);
                    }

                    public record Counts(long bizCount, long digitalCount) {

                        @JsonProperty("total")
                        public long total() {
                            return bizCount + digitalCount;
                        }
                    }

                    public record Message(String taskId, String processType, String orderNo, String nodeName,
                                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime createdAt,
                                          String region, Integer cardCount, String operator, String businessPurpose,
                                          String packageName, String cancelReason) {
                    }
                }
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                ideaFormatted, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        if (!edits.isEmpty()) {
            assertEquals(ideaFormatted, JavaCodeFormatter.applyEdits(ideaFormatted, edits),
                    "IDEA-formatted multiline records should produce ZERO diff");
        }

        // Also verify mis-indented input converges to exact IDEA output
        String misindented = """
                package com.sgit.core.approvaltodo.domain.vo;

                import com.fasterxml.jackson.annotation.JsonFormat;
                import com.fasterxml.jackson.annotation.JsonProperty;

                import java.time.LocalDateTime;
                import java.util.List;

                public record ApprovalTodoSummaryVO(Counts open, Counts close, Counts change, List<Message> messages,
                        Long settlementCount) {

                            @JsonProperty("total")
                            public long total() {
                                // settlementCount 在部门无 ISC 编码时为 null（无法统计），按 0 参与汇总
                                return open.total() + close.total() + change.total() + (settlementCount == null ? 0 : settlementCount);
                            }

                            public record Counts(long bizCount, long digitalCount) {

                                @JsonProperty("total")
                                public long total() {
                                    return bizCount + digitalCount;
                                }
                            }

                            public record Message(String taskId, String processType, String orderNo, String nodeName,
                                    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime createdAt,
                                    String region, Integer cardCount, String operator, String businessPurpose,
                                    String packageName, String cancelReason) {
                                    }
                        }
                """;

        List<TextEdit> fixEdits = JavaCodeFormatter.format(
                misindented, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        assertFalse(fixEdits.isEmpty());
        assertEquals(ideaFormatted, JavaCodeFormatter.applyEdits(misindented, fixEdits));
    }

    @Test
    void multilineMethodHeadersControlHeadersAndImplementsDoNotLeakContinuationIndentIntoBody() {
        String ideaFormatted = """
                package demo;

                import java.io.IOException;
                import java.io.Serializable;

                public class ServiceImpl
                        extends Object
                        implements Serializable {

                    public void process(String first, String second,
                                        int third) throws IOException {
                        if (first != null &&
                                second != null) {
                            call(first,
                                    second);
                        }
                    }

                    private void call(String a, String b) {
                    }
                }
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                ideaFormatted, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        if (!edits.isEmpty()) {
            assertEquals(ideaFormatted, JavaCodeFormatter.applyEdits(ideaFormatted, edits),
                    "Multiline headers and calls should match IDEA with zero diff");
        }
    }

    @Test
    void approvalTodoServiceMatchesIdeaZeroDiffEvenWhenEditorReportsTabSize8() {
        String ideaFormatted = """
                package com.sgit.core.approvaltodo.service;

                import com.mybatisflex.core.BaseMapper;
                import com.mybatisflex.core.query.QueryWrapper;
                import com.sgit.common.constant.HttpStatus;
                import com.sgit.common.constant.OrderStatusConstants;
                import com.sgit.common.exception.ServiceException;
                import com.sgit.common.utils.StringUtils;
                import com.sgit.core.approvaltodo.domain.vo.ApprovalTodoSummaryVO;
                import com.sgit.core.approvaltodo.domain.vo.ApprovalTodoSummaryVO.Counts;
                import com.sgit.core.approvaltodo.domain.vo.ApprovalTodoSummaryVO.Message;
                import com.sgit.core.changecard.mapper.WlwkChangeCardOrderMapper;
                import com.sgit.core.closecard.mapper.WlwkCloseCardOrderMapper;
                import com.sgit.core.opencard.domain.entity.WlwkOpenCardOrder;
                import com.sgit.core.opencard.mapper.WlwkOpenCardOrderMapper;
                import com.sgit.core.opencard.service.ApproverResolutionService;
                import com.sgit.core.opencard.service.WlwkOpenCardOrderService;
                import com.sgit.core.rc.domain.WlwkRcConfirmRecord;
                import com.sgit.core.rc.service.WlwkIndexService;
                import com.sgit.flowable.constant.ProcessConstants;
                import com.sgit.flowable.utils.FlowableQueryHelper;
                import com.sgit.framework.utils.SecurityUtils;
                import com.sgit.system.domain.entity.SysDept;
                import com.sgit.system.domain.model.LoginUser;
                import lombok.Data;
                import lombok.RequiredArgsConstructor;
                import org.springframework.stereotype.Service;

                import java.time.LocalDateTime;
                import java.util.Comparator;
                import java.util.List;
                import java.util.Set;
                import java.util.stream.Stream;

                @Service
                @RequiredArgsConstructor
                public class ApprovalTodoService {

                    private static final String BIZ_APPROVING = ProcessConstants.CATEGORY_BIZ_APPROVING;
                    private static final String WAIT_ASSIGN_BIZ = ProcessConstants.CATEGORY_WAIT_ASSIGN_BIZ;
                    private static final String DIGITAL_APPROVING = ProcessConstants.CATEGORY_DIGITAL_APPROVING;
                    private static final String WAIT_ASSIGN_DIGITAL = ProcessConstants.CATEGORY_WAIT_ASSIGN_DIGITAL;
                    private static final int MESSAGE_LIMIT = 4;
                    // 结算确认消息无 taskId（不走 Flowable），比较器需 null 安全，避免自然排序 NPE
                    private static final Comparator<Message> NEWEST_FIRST = Comparator
                            .comparing(Message::createdAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                            .thenComparing(Message::taskId, Comparator.nullsFirst(Comparator.naturalOrder()))
                            .reversed();

                    private final WlwkOpenCardOrderMapper openCardOrderMapper;
                    private final WlwkCloseCardOrderMapper closeCardOrderMapper;
                    private final WlwkChangeCardOrderMapper changeCardOrderMapper;
                    private final ApproverResolutionService approverResolutionService;
                    private final WlwkOpenCardOrderService openCardOrderService;
                    private final WlwkIndexService wlwkIndexService;

                    public ApprovalTodoSummaryVO querySummary() {
                        LoginUser loginUser = SecurityUtils.getLoginUser();
                        String username = loginUser.getUsername();
                        if (StringUtils.isBlank(username)) {
                            throw new ServiceException("获取用户账户异常", HttpStatus.UNAUTHORIZED);
                        }
                        Set<String> roleKeys = approverResolutionService.getUserRoleKeys(loginUser.getUserId());

                        List<SummaryRow> open = queryRecent(openCardOrderMapper, "wlwk_open_card_order", username, roleKeys,
                                "apply_count AS card_count", "operator", "biz_major", "biz_major_custom",
                                "package_name", "package_name_custom", "card_period", "is_share_pool");
                        List<SummaryRow> close = queryRecent(closeCardOrderMapper, "wlwk_close_card_order", username, roleKeys,
                                "card_count", "cancel_reason", "cancel_reason_custom");
                        List<SummaryRow> change = queryRecent(changeCardOrderMapper, "wlwk_change_card_order", username, roleKeys,
                                "card_count", "target_package AS package_name");

                        SysDept dept = loginUser.getUser().getDept();
                        boolean settlementVisible = dept != null && StringUtils.isNotBlank(dept.getUnicode());
                        List<WlwkRcConfirmRecord> settlements = settlementVisible
                                ? wlwkIndexService.countRcConfirmSummary() : List.of();

                        List<Message> messages = Stream.of(
                                        open.stream().map(this::toOpenMessage),
                                        close.stream().map(this::toCloseMessage),
                                        change.stream().map(row -> toMessage("change", row, null, null, row.getPackageName(), null)),
                                        settlements.stream().map(this::toSettlementMessage))
                                .flatMap(stream -> stream)
                                .sorted(NEWEST_FIRST)
                                .limit(MESSAGE_LIMIT)
                                .toList();
                        // 部门无 ISC 编码时无法统计结算确认，返回 null（前端展示"暂无数据"），与 0（确无待办）区分
                        Long settlementCount = settlementVisible ? (long) settlements.size() : null;
                        return new ApprovalTodoSummaryVO(toCounts(open), toCounts(close), toCounts(change), messages, settlementCount);
                    }

                    private List<SummaryRow> queryRecent(BaseMapper<?> mapper, String orderTable, String username, Set<String> roleKeys,
                                                         String... businessColumns) {
                        // 窗口计数覆盖全部匹配任务，LIMIT 仅限制预览行数。
                        QueryWrapper query = QueryWrapper.create()
                                .select(orderTable + ".order_no AS order_no", "city_name", "county_name",
                                        "art.id_ AS task_id", "art.name_ AS node_name",
                                        "art.create_time_ AS created_at",
                                        "COUNT(CASE WHEN art.category_ IN ('" + WAIT_ASSIGN_BIZ + "', '" + BIZ_APPROVING
                                                + "') THEN 1 END) OVER () AS biz_count",
                                        "COUNT(CASE WHEN art.category_ IN ('" + WAIT_ASSIGN_DIGITAL + "', '" + DIGITAL_APPROVING
                                                + "') THEN 1 END) OVER () AS digital_count")
                                .select(businessColumns)
                                .from(orderTable)
                                .where(orderTable + ".del_flag = ?", "0")
                                .and(orderTable + ".order_status NOT IN (?, ?, ?, ?)", OrderStatusConstants.DRAFT,
                                        OrderStatusConstants.COMPLETED, OrderStatusConstants.CANCELLED, OrderStatusConstants.WITHDRAWN);
                        FlowableQueryHelper.applyApprovalStageFilter(query);
                        FlowableQueryHelper.applyTodoVisibility(query, orderTable, "instance_id", username, roleKeys);
                        query.orderBy("art.create_time_", false).orderBy("art.id_", false).limit(MESSAGE_LIMIT);
                        return mapper.selectListByQueryAs(query, SummaryRow.class);
                    }

                    private Counts toCounts(List<SummaryRow> rows) {
                        if (rows.isEmpty()) {
                            return new Counts(0, 0);
                        }
                        SummaryRow row = rows.getFirst();
                        return new Counts(row.getBizCount(), row.getDigitalCount());
                    }

                    private Message toOpenMessage(SummaryRow row) {
                        WlwkOpenCardOrder order = new WlwkOpenCardOrder();
                        order.setBizMajor(row.getBizMajor());
                        order.setBizMajorCustom(row.getBizMajorCustom());
                        order.setPackageName(row.getPackageName());
                        order.setPackageNameCustom(row.getPackageNameCustom());
                        order.setCardPeriod(row.getCardPeriod());
                        order.setIsSharePool(row.getIsSharePool());
                        String businessPurpose = StringUtils.isAllBlank(row.getBizMajor(), row.getBizMajorCustom())
                                ? null : openCardOrderService.resolveBizMajorDesc(order);
                        String packageName = StringUtils.isAllBlank(row.getPackageName(), row.getPackageNameCustom())
                                ? null : openCardOrderService.resolvePackageNameDesc(order);
                        String operator = dictLabel("sim_operator", row.getOperator());
                        return toMessage("open", row, operator, businessPurpose, packageName, null);
                    }

                    private Message toCloseMessage(SummaryRow row) {
                        String reason = StringUtils.isNotBlank(row.getCancelReasonCustom())
                                ? row.getCancelReasonCustom() : dictLabel("sim_cancel_reason", row.getCancelReason());
                        return toMessage("close", row, null, null, null, reason);
                    }

                    /**
                     * 结算确认待办消息：批次号作单据号参与统一流水预览；不走 Flowable，无任务与节点信息。
                     */
                    private Message toSettlementMessage(WlwkRcConfirmRecord record) {
                        return new Message(null, "settlement", record.getBatchNo(), null, record.getCreateTime(),
                                StringUtils.firstNonBlank(record.getCounty(), record.getCity()),
                                record.getCardNumTotal(), record.getOperator(), null, null, null);
                    }

                    private String dictLabel(String type, String value) {
                        return StringUtils.isBlank(value) ? null : openCardOrderService.getDictLabel(type, value, value);
                    }

                    private Message toMessage(String processType, SummaryRow row, String operator, String businessPurpose,
                                              String packageName, String cancelReason) {
                        return new Message(row.getTaskId(), processType, row.getOrderNo(), row.getNodeName(), row.getCreatedAt(),
                                StringUtils.firstNonBlank(row.getCountyName(), row.getCityName()), row.getCardCount(), operator,
                                businessPurpose, packageName, cancelReason);
                    }

                    /**
                     * 待办汇总查询投影行：Flowable 运行时任务与工单表（开卡/销卡/调套）联查的概要数据，
                     * 供待办计数与消息预览拼装使用；三类单据共用同一投影，标注单据类型的字段仅该类单据有值。
                     */
                    @Data
                    private static class SummaryRow {
                        /** Flowable 运行时任务 ID */
                        private String taskId;
                        /** 工单号 */
                        private String orderNo;
                        /** 当前流程节点名称（如"业务部门审批"） */
                        private String nodeName;
                        /** 任务创建时间 */
                        private LocalDateTime createdAt;
                        /** 地市名称 */
                        private String cityName;
                        /** 区县名称 */
                        private String countyName;
                        /** 卡数量（开卡=申请开卡数量，销卡=待销卡总数，调套=变更卡数量） */
                        private Integer cardCount;
                        /** 运营商（开卡单，对应字典 sim_operator） */
                        private String operator;
                        /** 业务用途字典编码（开卡单，如 01-用电信息采集、other-其他） */
                        private String bizMajor;
                        /** 自定义业务用途说明（开卡单） */
                        private String bizMajorCustom;
                        /** 套餐名称（开卡单为所办套餐，调套单为目标套餐） */
                        private String packageName;
                        /** 自定义套餐名称（开卡单） */
                        private String packageNameCustom;
                        /** 卡周期：年卡/月卡（开卡单） */
                        private String cardPeriod;
                        /** 是否共享池：1-共享，0-独享（开卡单） */
                        private String isSharePool;
                        /** 销卡原因字典编码（销卡单，对应字典 sim_cancel_reason） */
                        private String cancelReason;
                        /** 销卡原因补充说明（销卡单，选填） */
                        private String cancelReasonCustom;
                        /** 窗口计数：可见范围内业务侧待办总数（待指派业务审批+业务审批中），不受预览行数限制 */
                        private long bizCount;
                        /** 窗口计数：可见范围内数字化侧待办总数（待指派数字化审批+数字化审批中），不受预览行数限制 */
                        private long digitalCount;
                    }
                }
                """;

        // Even if VS Code's detectIndentation mis-reports tabSize=8, IDEA preset (indentSize=0) must use 4 spaces
        FormattingOptions detectedTab8 = new FormattingOptions(8, true);
        List<TextEdit> edits = JavaCodeFormatter.format(
                ideaFormatted, detectedTab8, JavaCodeFormatter.FormatSettings.defaults()
        );
        if (!edits.isEmpty()) {
            assertEquals(ideaFormatted, JavaCodeFormatter.applyEdits(ideaFormatted, edits),
                    "ApprovalTodoService should produce ZERO diff against IntelliJ IDEA");
        }
    }

    @Test
    void formatEmitsMinimalGranularEditsInsteadOfFullDocumentReplacement() {
        String src = """
                package demo;

                import java.util.Map;
                import java.util.List;

                public class StableCursorDemo {

                    private final List<String> items = List.of();

                    public int unchangedMethod() {
                        int x = 1 + 2;
                        int y = 3 + 4;
                        return x + y;
                    }

                    public int needsFix() {
                        int z=5+6;
                        return z;
                    }
                }
                """;

        List<TextEdit> edits = JavaCodeFormatter.format(
                src, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()
        );
        assertEquals(2, edits.size(), "Expected 2 separate minimal hunks (unused import + line 16 spacing), got: " + edits);
        // Hunk 1: only touches the unused import line (line 2), never the middle of the file
        assertEquals(2, edits.get(0).getRange().getStart().getLine());
        assertTrue(edits.get(0).getRange().getEnd().getLine() <= 3);
        // Hunk 2: only touches line 16 (`int z=5+6;`) at the changed characters
        assertEquals(16, edits.get(1).getRange().getStart().getLine());
        assertEquals(16, edits.get(1).getRange().getEnd().getLine());
        assertTrue(edits.get(1).getRange().getStart().getCharacter() > 0,
                "Single-line edit should trim unchanged leading prefix: " + edits.get(1));

        String applied = JavaCodeFormatter.applyEdits(src, edits);
        assertFalse(applied.contains("java.util.Map"));
        assertTrue(applied.contains("        int z = 5 + 6;\n"));
        // Formatting again must be a no-op
        assertTrue(JavaCodeFormatter.format(applied, LSP_4_SPACES, JavaCodeFormatter.FormatSettings.defaults()).isEmpty());
    }
}
