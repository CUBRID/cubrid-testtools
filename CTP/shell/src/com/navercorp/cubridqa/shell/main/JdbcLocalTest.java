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
package com.navercorp.cubridqa.shell.main;

import com.navercorp.cubridqa.common.ConfigParameterConstants;
import com.navercorp.cubridqa.common.LocalInvoker;
import com.navercorp.cubridqa.shell.common.CommonUtils;
import com.navercorp.cubridqa.shell.common.Constants;
import com.navercorp.cubridqa.shell.common.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;

public class JdbcLocalTest {

    private static final Pattern HARNESS_FRAME =
            Pattern.compile(
                    "\\s+at (?:[^/(]*/){0,2}(org\\.junit\\.|junit\\.|sun\\.reflect\\.|jdk\\.internal\\.reflect\\.|java\\.lang\\.reflect\\.|"
                            + "com\\.navercorp\\.cubridqa\\.shell\\.main\\.)");
    private static final int MAX_NEXT_EXCEPTIONS = 10;
    private static final int MAX_NEXT_EXCEPTION_CHARS = 1000;

    private Context context;
    Log runCaseLog;
    String category;
    private int totalCaseCount = 0;
    private int failCaseCount = 0;
    private int succCaseCount = 0;

    public JdbcLocalTest(Context context) {
        this.context = context;

        category = context.getProperty(ConfigParameterConstants.TEST_CATEGORY, "jdbc").trim();
        ;
        if (CommonUtils.isEmpty(category)) {
            category = "jdbc";
        }

        context.setTestCategory(category);
        this.context.setLogDir("jdbc");

        String buildId =
                context.getProperty(
                        ConfigParameterConstants.TEST_BUILD_ID,
                        (ConfigParameterConstants.TEST_BUILD_ID).toUpperCase(),
                        false);
        if (!CommonUtils.isEmpty(buildId)) {
            context.setTestBuild(buildId);
        }

        String buildBit =
                context.getProperty(
                        ConfigParameterConstants.TEST_BUILD_BITS,
                        (ConfigParameterConstants.TEST_BUILD_BITS).toUpperCase(),
                        false);
        if (!CommonUtils.isEmpty(buildBit)) {
            context.setVersion(buildBit);
        }

        runCaseLog =
                new Log(
                        CommonUtils.concatFile(context.getCurrentLogDir(), "run_case_details.log"),
                        false);
        this.context.setTestCaseRoot(
                com.navercorp.cubridqa.common.CommonUtils.translateVariable(
                        this.context.getTestCaseRoot()));
    }

    private void start() {
        String scenarioDir = this.context.getTestCaseRoot();
        try {
            if (scenarioDir == null || scenarioDir.length() <= 0) {
                out("[ERROR]:", " Scenario is not configured.", true);
                return;
            }

            ArrayList<JdbcCaseMethodBean> testCaseList = getAllTestCase(scenarioDir);
            int totalCase =
                    (testCaseList == null || testCaseList.isEmpty()) ? 0 : testCaseList.size();
            out("[INFO]: ", "Test Start!", true);
            out("[INFO]: ", "Total Case:" + totalCase, true);
            if (totalCase > 0) {
                totalCaseCount = totalCase;
                context.getFeedback().onTaskStartEvent(context.getTestBuild());
                context.getFeedback().setTotalTestCase(totalCaseCount, 0, 0);
                out("[INFO]: ", "TEST BUILD:" + context.getTestBuild(), true);
                for (int i = 0; i < totalCase; i++) {
                    JdbcCaseMethodBean jdbcCaseMethodBean =
                            (JdbcCaseMethodBean) testCaseList.get(i);
                    runTests(jdbcCaseMethodBean);
                }

            } else {
                out("[ERROR]: ", "Not found any test cases.", true);
                return;
            }
        } catch (Exception ex) {
            ex.printStackTrace();
        } finally {
            out("[INFO]: ", "Test Finished!", true);
            out("", "==================== Test Summary ====================", false);
            out("[INFO]: ", "Total Case:" + totalCaseCount, true);
            out("[INFO]: ", "Success Case:" + succCaseCount, true);
            out("[INFO]: ", "Fail Case:" + failCaseCount, true);
            this.runCaseLog.close();
            System.out.println();
            this.context.getFeedback().onTaskStopEvent();
        }
    }

    private void runTests(JdbcCaseMethodBean caseMethodBean) {
        boolean isSucc = false;
        String res = "";
        String failureMessage = "";
        Result result = null;
        String caseFile = caseMethodBean.getCaseFile();
        String methodName = caseMethodBean.getMethodName();
        final PrintStream origStdout = System.out;
        final PrintStream origStderr = System.err;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(baos);
        System.setOut(ps);
        System.setErr(ps);
        Request req = caseMethodBean.getRequest();
        try {
            JUnitCore core = new JUnitCore();
            RunListener listener = new RunListener();
            core.addListener(listener);
            result = core.run(req);
        } catch (Exception ex) {
            ex.printStackTrace();
            out("[ERROR]: ", ex.getMessage(), true);
            failureMessage += ex.getMessage();
        }

        if (result != null && result.wasSuccessful()) {
            isSucc = true;
            succCaseCount++;
        } else {
            isSucc = false;
            try {
                failureMessage += result == null ? "" : describe(result.getFailures());
            } catch (Throwable t) {
                // an exception of the test case that cannot be printed must not end the run
                failureMessage += "[the failure cannot be written: " + t.getClass().getName() + "]";
            }
            failCaseCount++;
        }

        long runTime = result == null ? 0 : result.getRunTime();
        if (failureMessage.length() > 0) {
            res += Constants.LINE_SEPARATOR + failureMessage;
        }
        System.out.flush();
        System.err.flush();
        if (baos.toString() != null && baos.toString().trim().length() > 0) {
            res += Constants.LINE_SEPARATOR + baos.toString();
        }

        System.setOut(origStdout);
        System.setErr(origStderr);
        out(
                "[TESTCASE]: ",
                caseFile + " => " + methodName + "() => " + (isSucc ? "OK" : "NOK"),
                true);
        out("[ELAPSE TIME(ms)]: ", String.valueOf(runTime), true);
        if (res.trim().length() > 0) out("[RUNTIME LOG]: ", Constants.LINE_SEPARATOR + res, true);
        out("", "===================================================", true);
        context.getFeedback()
                .onTestCaseStopEvent(
                        caseFile + " => " + methodName + "()",
                        isSucc,
                        runTime,
                        isSucc ? null : res,
                        "local",
                        false,
                        false,
                        Constants.SKIP_TYPE_NO,
                        0);
    }

    /**
     * Every failure with its exception, message, causes and stack. The frames of JUnit, of the
     * reflection under it and of this class are the same in every failure and are left out.
     */
    static String describe(List<Failure> failures) {
        StringBuilder text = new StringBuilder();
        for (Failure failure : failures) {
            for (String line : failure.getTrace().split("\r?\n")) {
                if (!HARNESS_FRAME.matcher(line).lookingAt()) {
                    text.append(line).append(Constants.LINE_SEPARATOR);
                }
            }
            appendNextExceptions(text, failure.getException());
        }
        return text.toString();
    }

    /**
     * The further exceptions of a failed batch, which a stack trace does not show: one for each
     * further statement that failed. The chains may refer to themselves or to one of the causes.
     */
    private static void appendNextExceptions(StringBuilder text, Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        List<Throwable> causes = new ArrayList<Throwable>();
        for (Throwable t = failure; t != null && seen.add(t); t = t.getCause()) {
            causes.add(t);
        }

        int count = 0;
        for (Throwable cause : causes) {
            if (!(cause instanceof SQLException)) continue;

            SQLException next = ((SQLException) cause).getNextException();
            for (; next != null && seen.add(next); next = next.getNextException()) {
                if (++count > MAX_NEXT_EXCEPTIONS) {
                    text.append("... more next exceptions").append(Constants.LINE_SEPARATOR);
                    return;
                }
                String line = "Next exception: " + next;
                if (line.length() > MAX_NEXT_EXCEPTION_CHARS) {
                    line = line.substring(0, MAX_NEXT_EXCEPTION_CHARS) + "...";
                }
                text.append(line).append(Constants.LINE_SEPARATOR);
            }
        }
    }

    private String convertCaseName(String caseFullName) {
        if (caseFullName == null || caseFullName.length() < 0) return null;

        String caseUnityName =
                com.navercorp.cubridqa.common.CommonUtils.concatFile(caseFullName, "");
        String caseName = "";
        if (this.context.getTestCaseRoot().endsWith(File.separator)) {
            caseName =
                    caseUnityName.substring(
                            this.context.getTestCaseRoot().length() + "src/".length(),
                            caseUnityName.length());
        } else {
            caseName =
                    caseUnityName.substring(
                            this.context.getTestCaseRoot().length()
                                    + File.separator.length()
                                    + "src/".length(),
                            caseUnityName.length());
        }

        String caseWithPackageName = caseName.replaceAll(File.separator, ".");
        return caseWithPackageName == null
                ? caseWithPackageName
                : caseWithPackageName.substring(0, caseWithPackageName.indexOf(".class"));
    }

    private static String getAllTestCaseScripts(String dir) {
        return "find " + dir + " -name \"*.class\" -type f -print";
    }

    private void out(String header, String out, boolean showConsole) {
        boolean needHeader = false;
        if (header != null && header.length() > 0) needHeader = true;

        if (showConsole) System.out.println(needHeader ? (header + out) : out);
        this.runCaseLog.println(needHeader ? (header + out) : out);
    }

    private ArrayList<JdbcCaseMethodBean> getAllTestCase(String scenarioPath) {
        ArrayList<JdbcCaseMethodBean> caseList = null;
        if (scenarioPath == null) return caseList;

        caseList = new ArrayList<JdbcCaseMethodBean>();
        String result =
                LocalInvoker.exec(
                        getAllTestCaseScripts(this.context.getTestCaseRoot()),
                        LocalInvoker.SHELL_TYPE_LINUX,
                        false);
        String[] tcArray = result.split("\n");
        for (String tc : tcArray) {
            tc = tc.trim();
            if (tc.equals("")) continue;

            String className = tc.substring(tc.lastIndexOf(File.separator) + 1, tc.length());
            if (className == null || className.indexOf("$") != -1) continue;

            String caseClassNameWithoutExt = convertCaseName(tc);
            try {
                Class<?> cls =
                        Class.forName(
                                caseClassNameWithoutExt, false, this.getClass().getClassLoader());
                Method[] methods = cls.getDeclaredMethods();
                if (methods == null || methods.length <= 0) continue;
                for (Method m : methods) {
                    // a lambda in testX() compiles to lambda$testX$0, which matches the name check
                    // below
                    if (m.isSynthetic()) continue;

                    String methodName = m.getName();
                    boolean isTestAnnotationMethod = m.isAnnotationPresent(org.junit.Test.class);
                    boolean isIgnoreTestAnnotationMethod =
                            m.isAnnotationPresent(org.junit.Ignore.class);
                    if (isIgnoreTestAnnotationMethod) continue;

                    if (isTestAnnotationMethod
                            || (methodName != null
                                    && methodName.toUpperCase().indexOf("TEST") != -1)) {
                        JdbcCaseMethodBean jCaseMethodBean = new JdbcCaseMethodBean();
                        Request request = Request.method(cls, methodName);
                        jCaseMethodBean.setCaseFile(tc.replaceAll("\\.class", ".java"));
                        jCaseMethodBean.setMethodName(methodName);
                        jCaseMethodBean.setRequest(request);
                        jCaseMethodBean.setClassPackageFullName(caseClassNameWithoutExt);
                        caseList.add(jCaseMethodBean);
                    }
                }

            } catch (ClassNotFoundException e) {
                e.printStackTrace();
            }
        }

        return caseList;
    }

    public static void main(String[] args) throws IOException, ClassNotFoundException {
        if (args == null || args.length == 0) {
            System.out.println("[ERROR] jdbc.conf is missing!!");
            return;
        }

        String configFilename = args[0];
        Context context = new Context(configFilename);
        JdbcLocalTest test = new JdbcLocalTest(context);
        test.start();
    }

    class JdbcCaseMethodBean {
        private String caseFile;
        private Request request;
        private String classPackageFullName;
        private String methodName;

        public String getMethodName() {
            return methodName;
        }

        public void setMethodName(String methodName) {
            this.methodName = methodName;
        }

        public String getClassPackageFullName() {
            return classPackageFullName;
        }

        public void setClassPackageFullName(String classPackageFullName) {
            this.classPackageFullName = classPackageFullName;
        }

        public String getCaseFile() {
            return caseFile;
        }

        public void setCaseFile(String caseFile) {
            this.caseFile = caseFile;
        }

        public Request getRequest() {
            return request;
        }

        public void setRequest(Request request) {
            this.request = request;
        }
    }
}
