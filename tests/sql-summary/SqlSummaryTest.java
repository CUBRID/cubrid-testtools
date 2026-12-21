/**
 * Copyright (c) 2016, Search Solution Corporation. All rights reserved.
 *
 * <p>Redistribution and use in source and binary forms, with or without modification, are permitted
 * provided that the following conditions are met:
 *
 * <p>* Redistributions of source code must retain the above copyright notice, this list of
 * conditions and the following disclaimer.
 *
 * <p>* Redistributions in binary form must reproduce the above copyright notice, this list of
 * conditions and the following disclaimer in the documentation and/or other materials provided with
 * the distribution.
 *
 * <p>* Neither the name of the copyright holder nor the names of its contributors may be used to
 * endorse or promote products derived from this software without specific prior written permission.
 *
 * <p>THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
 * IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
 * FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
 * CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY
 * WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
import com.navercorp.cubridqa.cqt.console.bean.CaseResult;
import com.navercorp.cubridqa.cqt.console.bean.Summary;
import com.navercorp.cubridqa.cqt.console.bean.SummaryInfo;
import com.navercorp.cubridqa.cqt.console.bean.Test;
import com.navercorp.cubridqa.cqt.console.bo.ConsoleBO;
import com.navercorp.cubridqa.cqt.console.util.JunitXmlWriter;
import com.navercorp.cubridqa.cqt.console.util.TestUtil;
import com.navercorp.cubridqa.cqt.webconsole.WebModel;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public class SqlSummaryTest {
    private static int failures;
    private static Path root;

    private static void check(boolean ok, String message) {
        if (!ok) {
            failures++;
            System.err.println("FAIL " + message);
        }
    }

    private static void equal(Object expected, Object actual, String message) {
        check(expected.equals(actual), message + " expected=" + expected + " actual=" + actual);
    }

    private static Map<String, Integer> multiset(List<String> values) {
        Map<String, Integer> result = new TreeMap<String, Integer>();
        for (String value : values)
            result.put(value, result.containsKey(value) ? result.get(value) + 1 : 1);
        return result;
    }

    private static List<String> names(List<CaseResult> cases) {
        List<String> result = new ArrayList<String>();
        for (CaseResult item : cases) result.add(item.getCaseFile());
        return result;
    }

    private static final class Fixture {
        final Test test;
        final Path scenario;
        final Path result;
        final String type;
        final Map<String, String> paths = new HashMap<String, String>();

        Fixture(String name, int mode, String... cases) throws Exception {
            this(name, mode, "sql", cases);
        }

        Fixture(String name, int mode, String type, String[] cases) throws Exception {
            this(name, mode, type, "", cases);
        }

        Fixture(String name, int mode, String type, String rootSuffix, String[] cases)
                throws Exception {
            this("run-id", name, mode, type, rootSuffix, cases);
        }

        // A production scenario root ends with "/"; rootSuffix "/" reproduces that form.
        Fixture(
                String testId,
                String name,
                int mode,
                String type,
                String rootSuffix,
                String[] cases)
                throws Exception {
            this.test = new Test(testId);
            this.type = type;
            Path base = root.resolve(name);
            scenario = base.resolve("scenario/" + type);
            result = base.resolve("sql/result/" + testId);
            test.setScenarioRootPath(scenario.toString() + rootSuffix);
            test.setResult_dir(result.toString());
            test.setTestType(type);
            test.setTestTypeAlias(type);
            test.setTestBit("64bit");
            test.setRunMode(mode);
            test.setSiteRunTimes(1);
            test.setDbId("testdb");
            for (String namePart : cases) {
                Path path = scenario.resolve(namePart);
                Files.createDirectories(path.getParent());
                Files.write(path, new byte[0]);
                Path answer = Paths.get(TestUtil.getAnswerFile(path.toString()));
                Files.createDirectories(answer.getParent());
                Files.write(answer, new byte[0]);
                paths.put(namePart, path.toString());
                test.getCaseFileList().add(path.toString());
            }
            Method build = ConsoleBO.class.getDeclaredMethod("build", Test.class);
            build.setAccessible(true);
            build.invoke(new ConsoleBO(), test);
            for (String path : paths.values()) test.getCaseResultFromMap(path).setSuccessFul(true);
        }

        void verdict(String name, boolean run, boolean success, long time) {
            CaseResult item = test.getCaseResultFromMap(paths.get(name));
            item.setShouldRun(run);
            item.setSuccessFul(success);
            item.setTotalTime(time);
        }

        void summarize() throws Exception {
            TestUtil.makeSummary(test, test.getCatMap());
            if (test.getRunMode() == Test.MODE_RESULT) {
                for (String path : paths.values())
                    Files.createDirectories(Paths.get(TestUtil.getResultDir(test, path)));
                TestUtil.makeSummaryInfo(test, test.getCatMap(), null);
                TestUtil.saveResultSummary(test, test.getCatMap());
            }
            JunitXmlWriter.write(test, "offline-test", 0L, 0L);
        }

        Summary owner(String name) {
            String path = paths.get(name);
            return test.getSummaryFromMap(TestUtil.getResultDir(test, path));
        }

        void assertRows() throws Exception {
            Map<String, Integer> found = new TreeMap<String, Integer>();
            try (Stream<Path> files = Files.walk(result)) {
                for (Path file :
                        (Iterable<Path>)
                                files.filter(p -> p.getFileName().toString().equals("summary_info"))
                                        ::iterator) {
                    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                        for (String path : paths.values()) {
                            if (line.startsWith(path + ":")) {
                                String expectedDir = TestUtil.getResultDir(test, path);
                                equal(
                                        Paths.get(expectedDir),
                                        file.getParent(),
                                        "row directory for " + path);
                                CaseResult cr = test.getCaseResultFromMap(path);
                                String verdict =
                                        cr.isShouldRun() ? (cr.isSuccessFul() ? "ok" : "nok") : "";
                                equal(
                                        path + ":" + verdict + "    " + cr.getTotalTime() + "ms",
                                        line,
                                        "row verdict for " + path);
                                found.put(path, found.containsKey(path) ? found.get(path) + 1 : 1);
                            }
                        }
                    }
                }
            }
            equal(
                    multiset(new ArrayList<String>(paths.values())),
                    found,
                    "unique physical summary rows");
            assertHeaders();
            assertSerializedCounts();
        }

        // Each serialized summary.info node must count exactly the cases listed in its subtree.
        void assertSerializedCounts() throws Exception {
            try (Stream<Path> files = Files.walk(result)) {
                for (Path file :
                        (Iterable<Path>)
                                files.filter(p -> p.getFileName().toString().equals("summary.info"))
                                        ::iterator) {
                    Element top =
                            DocumentBuilderFactory.newInstance()
                                    .newDocumentBuilder()
                                    .parse(file.toFile())
                                    .getDocumentElement();
                    int[] listed = assertNodeCounts(top, file);
                    equal(
                            childText(top, "failCount"),
                            String.valueOf(listed[2]),
                            "top failCount equals nokList cases " + file);
                }
            }
        }

        // Returns the ok, notRun and nok cases listed in the subtree of node.
        int[] assertNodeCounts(Element node, Path file) {
            int[] listed = {
                countCases(node, "okList"),
                countCases(node, "notRunList"),
                countCases(node, "nokList")
            };
            for (Element child : childSummaries(node)) {
                int[] sub = assertNodeCounts(child, file);
                for (int i = 0; i < listed.length; i++) listed[i] += sub[i];
            }
            String where = childText(node, "catPath") + " in " + file;
            equal(
                    childText(node, "totalCount"),
                    String.valueOf(listed[0] + listed[1] + listed[2]),
                    "serialized totalCount " + where);
            equal(
                    childText(node, "successCount"),
                    String.valueOf(listed[0]),
                    "serialized successCount " + where);
            equal(
                    childText(node, "failCount"),
                    String.valueOf(listed[2]),
                    "serialized failCount " + where);
            return listed;
        }

        // Each summary_info header must equal its case rows plus its child category rows.
        void assertHeaders() throws Exception {
            try (Stream<Path> files = Files.walk(result)) {
                for (Path file :
                        (Iterable<Path>)
                                files.filter(p -> p.getFileName().toString().equals("summary_info"))
                                        ::iterator) {
                    Map<String, String> header = new HashMap<String, String>();
                    int[] rows = new int[3];
                    boolean body = false;
                    for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                        int colon = line.lastIndexOf(':');
                        if (colon == -1) continue;
                        String key = line.substring(0, colon).trim();
                        String[] value = line.substring(colon + 1).trim().split("\\s+");
                        if (!body) {
                            header.put(key, value[0]);
                            body = key.equals("SiteRunTimes");
                        } else if (key.endsWith("/")) {
                            rows[0] += Integer.parseInt(value[0]);
                            rows[1] += Integer.parseInt(value[1]);
                            rows[2] += Integer.parseInt(value[2]);
                        } else {
                            rows[0]++;
                            if (value[0].equals("ok")) rows[1]++;
                            else if (value[0].equals("nok")) rows[2]++;
                        }
                    }
                    equal(header.get("total"), String.valueOf(rows[0]), "rows total " + file);
                    equal(header.get("success"), String.valueOf(rows[1]), "rows success " + file);
                    equal(header.get("fail"), String.valueOf(rows[2]), "rows fail " + file);
                }
            }
        }

        void assertSerializedHierarchy(String... ownerCategories) throws Exception {
            Document doc =
                    DocumentBuilderFactory.newInstance()
                            .newDocumentBuilder()
                            .parse(result.resolve("summary.info").toFile());
            Element summary = doc.getDocumentElement();
            equal("1", childText(summary, "siteRunTimes"), type + " root site run times");
            List<Element> types = childSummaries(summary);
            equal(1, types.size(), type + " root category count");
            if (types.size() == 1) {
                Element typed = types.get(0);
                equal(type, childText(typed, "catPath"), type + " root category");
                List<String> categories = new ArrayList<String>();
                for (Element child : childSummaries(typed)) {
                    String category = childText(child, "catPath");
                    categories.add(category);
                    equal(
                            result.toString() + "/" + category,
                            childText(child, "resultDir"),
                            type + " serialized owner directory");
                }
                equal(
                        multiset(Arrays.asList(ownerCategories)),
                        multiset(categories),
                        type + " direct owner categories");
            }
            assertDistinctDirectories(summary);
        }

        void assertDistinctDirectories(Element parent) {
            String dir = childText(parent, "resultDir");
            for (Element child : childSummaries(parent)) {
                String childDir = childText(child, "resultDir");
                check(
                        !Paths.get(dir).normalize().equals(Paths.get(childDir).normalize()),
                        type + " parent and child share result directory " + childDir);
                assertDistinctDirectories(child);
            }
        }

        void assertJunit(String... expected) throws Exception {
            Path file = result.resolve("linux_" + type + "_64bit_release.xml");
            check(Files.exists(file), "JUnit exists " + file);
            if (!Files.exists(file)) return;
            Document doc =
                    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile());
            NodeList nodes = doc.getElementsByTagName("testcase");
            List<String> actual = new ArrayList<String>();
            for (int i = 0; i < nodes.getLength(); i++)
                actual.add(((Element) nodes.item(i)).getAttribute("name"));
            List<String> wanted = new ArrayList<String>();
            for (String name : expected) wanted.add(paths.get(name));
            equal(multiset(wanted), multiset(actual), "JUnit case identities");
            int expectedFailures = 0;
            int expectedSkipped = 0;
            for (String name : expected) {
                CaseResult item = test.getCaseResultFromMap(paths.get(name));
                if (!item.isShouldRun()) expectedSkipped++;
                else if (!item.isSuccessFul()) expectedFailures++;
            }
            equal(
                    expectedFailures,
                    doc.getElementsByTagName("failure").getLength(),
                    "JUnit failures");
            equal(
                    expectedSkipped,
                    doc.getElementsByTagName("skipped").getLength(),
                    "JUnit skipped");
            System.out.println(
                    "JUnit expected=" + expected.length + " actual=" + nodes.getLength());
        }
    }

    private static String childText(Element parent, String name) {
        NodeList nodes = parent.getElementsByTagName(name);
        for (int i = 0; i < nodes.getLength(); i++)
            if (nodes.item(i).getParentNode() == parent) return nodes.item(i).getTextContent();
        throw new AssertionError("Missing " + name);
    }

    private static int countCases(Element parent, String list) {
        int count = 0;
        NodeList lists = parent.getElementsByTagName(list);
        for (int i = 0; i < lists.getLength(); i++) {
            if (lists.item(i).getParentNode() != parent) continue;
            NodeList children = lists.item(i).getChildNodes();
            for (int j = 0; j < children.getLength(); j++)
                if (children.item(j) instanceof Element) count++;
        }
        return count;
    }

    private static List<Element> childSummaries(Element parent) {
        List<Element> result = new ArrayList<Element>();
        NodeList lists = parent.getElementsByTagName("childList");
        for (int i = 0; i < lists.getLength(); i++) {
            if (lists.item(i).getParentNode() != parent) continue;
            NodeList children = lists.item(i).getChildNodes();
            for (int j = 0; j < children.getLength(); j++) {
                if (children.item(j) instanceof Element
                        && ((Element) children.item(j)).getTagName().equals("summary"))
                    result.add((Element) children.item(j));
            }
        }
        return result;
    }

    private static void reportingCompatibility(String type, String rootSuffix) throws Exception {
        String label = type + (rootSuffix.isEmpty() ? "" : "-slash");
        String category = type + (rootSuffix.isEmpty() ? "//" : "/");
        Fixture disjoint =
                new Fixture(
                        label + "-compat",
                        Test.MODE_RESULT,
                        type,
                        rootSuffix,
                        new String[] {"parent/cases/a.sql", "other/cases/b.sql"});
        disjoint.summarize();
        disjoint.assertSerializedHierarchy(category + "parent", category + "other");
        disjoint.assertRows();
        disjoint.assertJunit("parent/cases/a.sql", "other/cases/b.sql");

        Fixture rootOwner =
                new Fixture(
                        label + "-root-owner",
                        Test.MODE_RESULT,
                        type,
                        rootSuffix,
                        new String[] {"cases/a.sql", "parent/cases/b.sql"});
        rootOwner.summarize();
        rootOwner.assertSerializedHierarchy(category + "parent");
        rootOwner.assertRows();
        rootOwner.assertJunit("cases/a.sql", "parent/cases/b.sql");
        equal(2, rootOwner.test.getSummary().getTotalCount(), type + " root owner total");
        equal(1, rootOwner.owner("cases/a.sql").getCaseList().size(), type + " root ownership");
        equal(
                1,
                rootOwner.owner("parent/cases/b.sql").getCaseList().size(),
                type + " child ownership");
    }

    private static void simple(String label, String... cases) throws Exception {
        Fixture f = new Fixture(label, Test.MODE_RESULT, cases);
        f.summarize();
        f.assertRows();
        f.assertJunit(cases);
        equal(cases.length, f.test.getSummary().getTotalCount(), label + " total");
        equal(
                multiset(new ArrayList<String>(f.paths.values())),
                multiset(names(f.test.getSummary().getCaseList())),
                label + " group aggregate cases");
        System.out.println(
                label + " rows=" + cases.length + " total=" + f.test.getSummary().getTotalCount());
    }

    private static void mixed(String label, String rootSuffix, String... cases) throws Exception {
        Fixture f = new Fixture(label, Test.MODE_RESULT, "sql", rootSuffix, cases);
        f.verdict("parent/cases/a.sql", true, true, 7);
        f.verdict("parent/child/cases/b.sql", true, false, 11);
        f.verdict("parent/child/grand/cases/c.sql", false, false, 99);
        f.summarize();
        f.assertRows();
        f.assertJunit(
                "parent/cases/a.sql",
                "parent/cases/a2.sql",
                "parent/child/cases/b.sql",
                "parent/child/grand/cases/c.sql",
                "other/cases/d.sql");
        Summary rootSummary = f.test.getSummary();
        equal(5, rootSummary.getTotalCount(), label + " total");
        equal(3, rootSummary.getSuccessCount(), label + " success");
        equal(1, rootSummary.getFailCount(), label + " fail");
        equal(18L, rootSummary.getTotalTime(), label + " time");
        equal(
                multiset(new ArrayList<String>(f.paths.values())),
                multiset(names(rootSummary.getCaseList())),
                label + " group aggregate cases");
        Summary parent = f.owner("parent/cases/a.sql");
        Summary child = f.owner("parent/child/cases/b.sql");
        Summary grand = f.owner("parent/child/grand/cases/c.sql");
        equal(
                multiset(
                        Arrays.asList(
                                f.paths.get("parent/cases/a.sql"),
                                f.paths.get("parent/cases/a2.sql"))),
                multiset(names(parent.getCaseList())),
                label + " parent ownership");
        equal(
                multiset(Collections.singletonList(f.paths.get("parent/child/cases/b.sql"))),
                multiset(names(child.getCaseList())),
                label + " child ownership");
        equal(4, parent.getTotalCount(), label + " parent total");
        equal(2, child.getTotalCount(), label + " child total");
        equal(1, grand.getTotalCount(), label + " grandchild total");
        check(parent.getChildSummaryMap().containsValue(child), label + " parent links child");
        check(child.getChildSummaryMap().containsValue(grand), label + " child links grandchild");
        SummaryInfo parentInfo = f.test.getSummaryInfoFromMap(parent.getResultDir());
        SummaryInfo childInfo = f.test.getSummaryInfoFromMap(child.getResultDir());
        equal(2, parentInfo.getOkList().size(), label + " passing SummaryInfo");
        equal(1, childInfo.getNokList().size(), label + " failing SummaryInfo");
        SummaryInfo info = f.test.getSummaryInfoFromMap(grand.getResultDir());
        equal(1, info.getNotRunList().size(), label + " skipped SummaryInfo");
        String first =
                new String(
                        Files.readAllBytes(f.result.resolve("linux_sql_64bit_release.xml")),
                        StandardCharsets.UTF_8);
        f.summarize();
        equal(5, f.test.getSummary().getTotalCount(), label + " repeated total");
        equal(
                multiset(new ArrayList<String>(f.paths.values())),
                multiset(names(f.test.getSummary().getCaseList())),
                label + " repeated aggregate");
        equal(
                multiset(
                        Arrays.asList(
                                f.paths.get("parent/cases/a.sql"),
                                f.paths.get("parent/cases/a2.sql"))),
                multiset(names(parent.getCaseList())),
                label + " repeated ownership");
        f.assertRows();
        f.assertJunit(
                "parent/cases/a.sql",
                "parent/cases/a2.sql",
                "parent/child/cases/b.sql",
                "parent/child/grand/cases/c.sql",
                "other/cases/d.sql");
        equal(
                first,
                new String(
                        Files.readAllBytes(f.result.resolve("linux_sql_64bit_release.xml")),
                        StandardCharsets.UTF_8),
                label + " repeated JUnit");
    }

    private static void noResult() throws Exception {
        Fixture f =
                new Fixture(
                        "no-result",
                        Test.MODE_NO_RESULT,
                        "parent/cases/a.sql",
                        "parent/child/cases/b.sql");
        f.summarize();
        equal(2, f.test.getSummary().getTotalCount(), "no-result total");
        for (String name : f.paths.keySet()) {
            String category = name.substring(0, name.indexOf("/cases/"));
            Path expected = f.scenario.resolve("result/run-id/sql").resolve(category).normalize();
            equal(
                    expected,
                    Paths.get(f.owner(name).getResultDir()).normalize(),
                    "no-result path " + name);
        }
        check(
                f.owner("parent/cases/a.sql")
                        .getChildSummaryMap()
                        .containsValue(f.owner("parent/child/cases/b.sql")),
                "no-result child link");
        f.summarize();
        equal(2, f.test.getSummary().getTotalCount(), "no-result repeated total");
        check(
                !Files.exists(f.result.resolve("linux_sql_64bit_release.xml")),
                "no-result emits no JUnit");
    }

    private static Summary findCategory(Summary current, String catPath) {
        if (catPath.equals(current.getCatPath())) return current;
        for (Summary child : current.getChildSummaryMap().values()) {
            Summary match = findCategory(child, catPath);
            if (match != null) return match;
        }
        return null;
    }

    private static void siteGroup() throws Exception {
        Fixture f = new Fixture("site-group", Test.MODE_RESULT, "region/SITE/branch/cases/x.sql");
        f.test.setSiteRunTimes(3);
        f.summarize();
        Summary group = findCategory(f.test.getSummary(), "sql/region/SITE");
        check(group != null, "site group exists");
        if (group != null) {
            equal(3, group.getSiteRunTimes(), "site group run times");
            equal(
                    multiset(
                            Collections.singletonList(
                                    f.paths.get("region/SITE/branch/cases/x.sql"))),
                    multiset(names(group.getCaseList())),
                    "site group aggregate");
            equal(
                    f.result.resolve("sql/region/SITE").normalize(),
                    Paths.get(group.getResultDir()).normalize(),
                    "site group path");
        }
        f.assertRows();
        f.assertJunit("region/SITE/branch/cases/x.sql");
    }

    private static void webConsoleMixed(String label, String rootSuffix) throws Exception {
        Fixture f =
                new Fixture(
                        "schedule_linux_sql_64bit_11_4",
                        label,
                        Test.MODE_RESULT,
                        "sql",
                        rootSuffix,
                        new String[] {
                            "parent/cases/a.sql",
                            "parent/cases/fail_a.sql",
                            "parent/child_fail/cases/b.sql",
                            "parent/child_ok/cases/c.sql",
                            "other/cases/d.sql"
                        });
        f.verdict("parent/cases/a.sql", true, true, 10);
        f.verdict("parent/cases/fail_a.sql", true, false, 12);
        f.verdict("parent/child_fail/cases/b.sql", true, false, 11);
        f.verdict("parent/child_ok/cases/c.sql", true, true, 5);
        f.verdict("other/cases/d.sql", true, true, 3);
        f.summarize();

        WebModel.SCENARIO_ROOT = f.scenario.toString();
        WebModel web = new WebModel(f.result.getParent().toString());
        Path mixedDir = f.result.resolve("sql/parent");
        String mixedHtml = web.showTestCase(mixedDir.toString() + "/");
        check(mixedHtml.contains("<td>Directory</td>"), label + " renders directory header");
        check(mixedHtml.contains("<td>Case</td>"), label + " renders case header");
        String childPrefix = "sql/" + (rootSuffix.isEmpty() ? "/" : "") + "parent/";
        check(
                mixedHtml.contains(
                        "show.jsp?p="
                                + f.result.resolve("sql/parent/child_fail").toString()
                                + "/'>"
                                + childPrefix
                                + "child_fail/</a>"),
                label + " child_fail show link");
        check(
                mixedHtml.contains(
                        "failure.jsp?p="
                                + f.result.resolve("sql/parent/child_fail").toString()
                                + "/'>1</a>"),
                label + " child_fail failure link");
        check(
                mixedHtml.contains(
                        "show.jsp?p="
                                + f.result.resolve("sql/parent/child_ok").toString()
                                + "/'>"
                                + childPrefix
                                + "child_ok/</a></td><td>1</td><td>1</td><td>0</td>"),
                label + " child_ok row");
        check(
                mixedHtml.contains(
                        "source.jsp?p="
                                + f.paths.get("parent/cases/a.sql")
                                + "'>"
                                + f.paths.get("parent/cases/a.sql")
                                + "</a></td><td>ok</td><td>10ms</td>"),
                label + " passing direct case row");
        check(
                mixedHtml.contains(
                        "compare.jsp?p="
                                + mixedDir.toString()
                                + "/fail_a.sql'>"
                                + f.paths.get("parent/cases/fail_a.sql")
                                + "</a></td><td>nok</td><td>12ms</td>"),
                label + " failing direct case row");

        String dirOnlyHtml = web.showTestCase(f.result.resolve("sql").toString());
        check(dirOnlyHtml.contains("<td>Directory</td>"), label + " dir-only header");
        check(!dirOnlyHtml.contains("<td>Case</td>"), label + " dir-only omits case header");

        Path otherDir = f.result.resolve("sql/other");
        String caseOnlyHtml = web.showTestCase(otherDir.toString() + "/");
        check(caseOnlyHtml.contains("<td>Case</td>"), label + " case-only header");
        check(!caseOnlyHtml.contains("<td>Directory</td>"), label + " case-only omits dir header");
        check(
                caseOnlyHtml.contains(
                        "source.jsp?p="
                                + f.paths.get("other/cases/d.sql")
                                + "'>"
                                + f.paths.get("other/cases/d.sql")
                                + "</a>"),
                label + " case-only row link");

        Path emptyDir = f.result.resolve("sql/empty");
        Files.createDirectories(emptyDir);
        String emptyHtml = web.showTestCase(emptyDir.toString());
        check(emptyHtml.contains("<td>Directory</td>"), label + " empty dir header");
        check(!emptyHtml.contains("<td>Case</td>"), label + " empty dir omits case header");
    }

    public static void main(String[] args) throws Exception {
        root = Paths.get(args[0]);
        for (Class<?> type :
                new Class<?>[] {
                    ConsoleBO.class,
                    TestUtil.class,
                    JunitXmlWriter.class,
                    Summary.class,
                    SummaryInfo.class,
                    CaseResult.class,
                    Test.class,
                    WebModel.class
                }) {
            String location = type.getProtectionDomain().getCodeSource().getLocation().toString();
            check(
                    Paths.get(type.getProtectionDomain().getCodeSource().getLocation().toURI())
                            .equals(Paths.get(args[1])),
                    type.getSimpleName() + " loaded from " + location);
        }
        System.out.println(
                "Production classes: "
                        + TestUtil.class.getProtectionDomain().getCodeSource().getLocation());
        reportingCompatibility("sql", "");
        reportingCompatibility("medium", "");
        reportingCompatibility("sql", "/");
        reportingCompatibility("medium", "/");
        simple("one", "parent/child/cases/b.sql");
        simple("disjoint", "parent/cases/a.sql", "other/cases/b.sql");
        simple("nested", "parent/cases/a.sql", "parent/child/cases/b.sql");
        mixed(
                "mixed",
                "",
                "parent/cases/a.sql",
                "parent/cases/a2.sql",
                "parent/child/cases/b.sql",
                "parent/child/grand/cases/c.sql",
                "other/cases/d.sql");
        mixed(
                "mixed-reversed",
                "",
                "other/cases/d.sql",
                "parent/child/grand/cases/c.sql",
                "parent/child/cases/b.sql",
                "parent/cases/a2.sql",
                "parent/cases/a.sql");
        mixed(
                "mixed-slash",
                "/",
                "parent/cases/a.sql",
                "parent/cases/a2.sql",
                "parent/child/cases/b.sql",
                "parent/child/grand/cases/c.sql",
                "other/cases/d.sql");
        mixed(
                "mixed-slash-reversed",
                "/",
                "other/cases/d.sql",
                "parent/child/grand/cases/c.sql",
                "parent/child/cases/b.sql",
                "parent/cases/a2.sql",
                "parent/cases/a.sql");
        noResult();
        siteGroup();
        webConsoleMixed("webconsole-mixed", "/");
        webConsoleMixed("webconsole-mixed-noslash", "");
        if (failures != 0) throw new AssertionError(failures + " checks failed");
        System.out.println("All SQL summary checks passed");
    }
}
