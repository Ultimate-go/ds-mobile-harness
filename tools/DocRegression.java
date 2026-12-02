package com.ds.harness;

import java.util.ArrayList;
import java.util.List;

/**
 * 文档检索回归集（D-16）：3 篇样例文档 + 20 条问答，断言 top-1 命中到正确文档与章节。
 * 纯 Java，无需设备：
 *   java -cp <classes> com.ds.harness.DocRegression
 * 退出码 0 表示全部命中。
 */
public class DocRegression {

    private static final class Doc {
        String id;
        String title;
        DocEngine.Parsed parsed;

        Doc(String id, String title, String text) {
            this.id = id;
            this.title = title;
            List<DocEngine.Page> pages = DocEngine.splitLogicalPages(text, 3000);
            this.parsed = DocEngine.parse(pages);
        }
    }

    private static final class Case {
        String q;
        String doc;
        String path;
        String note;

        Case(String q, String doc, String path, String note) {
            this.q = q;
            this.doc = doc;
            this.path = path;
            this.note = note;
        }
    }

    public static void main(String[] args) {
        List<Doc> docs = new ArrayList<Doc>();
        docs.add(new Doc("A", "差旅报销制度", ""
                + "第一章 总则\n"
                + "本制度适用于公司全体员工的费用报销，所有票据须真实合法。\n\n"
                + "第二章 差旅费\n"
                + "2.1 报销标准\n"
                + "| 城市级别 | 住宿标准 | 伙食补助 |\n"
                + "| 一线城市 | 600 元/晚 | 100 元/天 |\n"
                + "| 二线城市 | 450 元/晚 | 80 元/天 |\n"
                + "出差期间的城市间交通费凭票报销，高铁默认二等座。\n\n"
                + "2.2 报销流程\n"
                + "出差结束后 15 个工作日内在系统提交报销单，并上传发票扫描件。\n"));
        docs.add(new Doc("B", "2026 年度预算说明", ""
                + "第一部分 收入预算\n"
                + "预计全年营业收入 1.2 亿元，同比增长 18%。\n\n"
                + "第二部分 支出预算\n"
                + "2.1 研发投入\n"
                + "研发经费 3200 万元，占营业收入 26.7%，重点投向端侧模型与推理优化。\n\n"
                + "2.2 市场费用\n"
                + "市场推广费用 1500 万元，其中线上投放 900 万元。\n\n"
                + "第三部分 风险提示\n"
                + "汇率波动与供应链涨价可能影响全年毛利率 1.5 个百分点。\n"));
        docs.add(new Doc("C", "项目验收报告", ""
                + "一、项目概述\n"
                + "本项目为移动端离线文档检索系统，建设周期 2026 年 3 月至 10 月。\n\n"
                + "二、验收结论\n"
                + "系统通过功能验收与性能验收，20 页文档导入平均耗时 8 秒，检索命中率 87%。\n\n"
                + "三、遗留问题\n"
                + "扫描件 OCR 尚未接入，需在下一阶段补充。\n"));
        docs.add(new Doc("D", "员工手册", ""
                + "第一章 入职\n"
                + "《员工手册》适用于全体在职员工。\n"
                + "1.1 报到材料\n"
                + "新员工报到需携带身份证、学历证书与体检报告，入职当天办理工牌。\n"
                + "1.2 试用期\n"
                + "试用期为六个月，试用期工资为转正工资的 80%。\n\n"
                + "第二章 考勤\n"
                + "2.1 工作时间\n"
                + "标准工作时间为每周 40 小时，核心工作时段 10:00 至 16:00。\n"
                + "2.2 请假\n"
                + "年假按工龄计算，满一年 5 天，满十年 10 天。病假需提供医院证明。\n\n"
                + "第三章 离职\n"
                + "员工离职需提前 30 天提交书面申请，并完成工作交接。\n"));

        List<Case> cases = new ArrayList<Case>();
        cases.add(new Case("一线城市住宿标准是多少", "A", "2.1", "表格数字"));
        cases.add(new Case("伙食补助每天多少钱", "A", "2.1", "表格数字"));
        cases.add(new Case("出差坐高铁是什么座位", "A", "2.1", "正文"));
        cases.add(new Case("报销单什么时候提交", "A", "2.2", "流程"));
        cases.add(new Case("发票扫描件要上传吗", "A", "2.2", "流程"));
        cases.add(new Case("全年营业收入预计多少", "B", "1", "数字"));
        cases.add(new Case("研发经费占营业收入比例", "B", "2.1", "数字"));
        cases.add(new Case("市场推广线上投放金额", "B", "2.2", "数字"));
        cases.add(new Case("毛利率受什么影响", "B", "3", "风险"));
        cases.add(new Case("汇率波动风险", "B", "3", "风险"));
        cases.add(new Case("项目验收结论是什么", "C", "2", "结论"));
        cases.add(new Case("20 页文档导入平均耗时", "C", "2", "性能"));
        cases.add(new Case("OCR 遗留问题", "C", "3", "遗留"));
        cases.add(new Case("项目建设周期多久", "C", "1", "概述"));
        cases.add(new Case("端侧模型和推理优化", "B", "2.1", "投入方向"));
        cases.add(new Case("二线城市住宿标准 450", "A", "2.1", "表格数字"));
        cases.add(new Case("供应链涨价影响毛利率", "B", "3", "风险"));
        cases.add(new Case("移动端离线文档检索系统", "C", "1", "概述"));
        cases.add(new Case("同比增长 18%", "B", "1", "数字"));
        cases.add(new Case("15 个工作日内提交", "A", "2.2", "流程"));
        // ---- 第二批：第 4 篇文档 + 更自然的口语提问 ----
        cases.add(new Case("入职要带什么材料", "D", "1.1", "入职"));
        cases.add(new Case("试用期几个月", "D", "1.2", "试用期"));
        cases.add(new Case("试用期工资比例", "D", "1.2", "试用期"));
        cases.add(new Case("每周工作多少小时", "D", "2.1", "工时"));
        cases.add(new Case("核心工作时段是几点", "D", "2.1", "工时"));
        cases.add(new Case("年假几天", "D", "2.2", "请假"));
        cases.add(new Case("病假需要证明吗", "D", "2.2", "请假"));
        cases.add(new Case("离职提前多久申请", "D", "3", "离职"));
        cases.add(new Case("工牌怎么办理", "D", "1.1", "入职"));
        cases.add(new Case("满十年工龄年假", "D", "2.2", "请假"));
        cases.add(new Case("工作交接", "D", "3", "离职"));
        cases.add(new Case("转正工资 80%", "D", "1.2", "试用期"));
        cases.add(new Case("体检报告要带吗", "D", "1.1", "入职"));
        cases.add(new Case("二线城市住宿 450 元", "A", "2.1", "表格数字"));
        cases.add(new Case("城市间交通费怎么报", "A", "2.1", "正文"));
        cases.add(new Case("研发经费 3200 万", "B", "2.1", "数字"));
        cases.add(new Case("线上投放 900 万", "B", "2.2", "数字"));
        cases.add(new Case("毛利率 1.5 个百分点", "B", "3", "风险"));
        cases.add(new Case("检索命中率 87%", "C", "2", "性能"));
        cases.add(new Case("导入 8 秒", "C", "2", "性能"));
        cases.add(new Case("下一阶段补充 OCR", "C", "3", "遗留"));
        cases.add(new Case("2026 年 3 月至 10 月", "C", "1", "周期"));
        cases.add(new Case("营业收入 1.2 亿", "B", "1", "数字"));
        cases.add(new Case("二线城市伙食补助", "A", "2.1", "表格数字"));
        cases.add(new Case("报销单上传发票", "A", "2.2", "流程"));
        cases.add(new Case("员工手册 考勤", "D", "2.1", "手册"));
        cases.add(new Case("离职申请 30 天", "D", "3", "离职"));
        cases.add(new Case("满一年 5 天年假", "D", "2.2", "请假"));
        cases.add(new Case("试用期工资 转正", "D", "1.2", "试用期"));
        cases.add(new Case("本制度适用于哪些员工", "A", "1", "总则"));

        int pass = 0;
        List<String> fails = new ArrayList<String>();
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            DocEngine.Hit best = null;
            for (Doc d : docs) {
                for (DocEngine.Chunk ch : d.parsed.chunks) {
                    double s = DocEngine.score(c.q, ch.sectionTitle, ch.text, d.title);
                    if (s <= 0) continue;
                    if (best == null || s > best.score) {
                        best = new DocEngine.Hit();
                        best.docId = d.id;
                        best.docTitle = d.title;
                        best.sectionPath = ch.sectionPath;
                        best.sectionTitle = ch.sectionTitle;
                        best.text = ch.text;
                        best.pageStart = ch.pageStart;
                        best.score = s;
                    }
                }
            }
            String got = best == null ? "无命中"
                    : (best.docId + " §" + best.sectionPath + " (" + Math.round(best.score * 10) / 10.0 + ")");
            boolean ok = best != null && c.doc.equals(best.docId) && c.path.equals(best.sectionPath);
            System.out.println((ok ? "  OK  " : " FAIL ") + String.format("%2d", i + 1)
                    + " 期望 " + c.doc + " §" + c.path + " · 实际 " + got + " · " + c.note + " · " + c.q);
            if (ok) pass++;
            else fails.add(c.q + " → " + got);
        }

        System.out.println();
        System.out.println("PASS=" + pass + "/" + cases.size());
        if (!fails.isEmpty()) {
            System.out.println("失败项：");
            for (String f : fails) System.out.println("  - " + f);
            System.exit(1);
        }
    }
}
