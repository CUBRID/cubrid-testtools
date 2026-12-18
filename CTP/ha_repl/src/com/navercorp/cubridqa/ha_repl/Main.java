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
package com.navercorp.cubridqa.ha_repl;

import com.navercorp.cubridqa.common.CommonUtils;
import com.navercorp.cubridqa.common.Log;
import com.navercorp.cubridqa.ha_repl.common.Constants;
import com.navercorp.cubridqa.ha_repl.deploy.Deploy;
import com.navercorp.cubridqa.ha_repl.dispatch.Dispatch;
import com.navercorp.cubridqa.ha_repl.migrate.Convert;
import com.navercorp.cubridqa.shell.common.LocalInvoker;
import com.navercorp.cubridqa.shell.common.SSHConnect;
import java.io.File;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public class Main {
    public static void exec(String configFilename) throws Exception {

        Class.forName("cubrid.jdbc.driver.CUBRIDDriver").newInstance();

        Context context = new Context(configFilename);
        ArrayList<String> envList = context.getTestEnvList();
        System.out.println("Available Env: " + envList);

        if (envList.size() == 0) {
            throw new Exception("Not found any HA instance to test.");
        }

        String testRoot = context.getTestCaseRoot();
        boolean hasError = false;
        if (com.navercorp.cubridqa.common.CommonUtils.isEmpty(testRoot)) {
            hasError = true;
        } else {
            testRoot = testRoot.trim();
            File file = new File(testRoot);
            hasError = !file.exists();
        }
        if (hasError) {
            System.out.println(
                    "[ERROR] Not found test cases directory. Please check 'scenario' in test configuration file.");
            System.exit(-1);
        }

        String cubridPackageUrl = context.getCubridPackageUrl();
        if (!com.navercorp.cubridqa.common.CommonUtils.isEmpty(cubridPackageUrl)) {
            if (!CommonUtils.isAvailableURL(cubridPackageUrl)) {
                System.out.println();
                System.out.println(
                        "[ERROR]: Please confirm " + cubridPackageUrl + " url is available!");
                System.out.println("QUIT");
                System.exit(-1);
            }
            context.setBuildId(CommonUtils.getBuildId(cubridPackageUrl));
            context.setBuildBits(CommonUtils.getBuildBits(cubridPackageUrl));
            context.setReInstallTestBuildYn(true);
        } else {
            String envId = context.getTestEnvList().get(0);
            InstanceManager hostManager = new InstanceManager(context, envId);
            SSHConnect ssh = hostManager.getHost("master");
            String buildInfo =
                    com.navercorp.cubridqa.shell.common.CommonUtils.getBuildVersionInfo(ssh);
            if (CommonUtils.isEmpty(buildInfo)) {
                System.out.println(
                        "[ERROR]: Please confirm your build installation for local test!");
                System.out.println("QUIT");
                System.exit(-1);
            }

            hostManager.close();
            context.setBuildId(CommonUtils.getBuildId(buildInfo));
            context.setBuildBits(CommonUtils.getBuildBits(buildInfo));
            context.setReInstallTestBuildYn(false);

            if (ssh != null) ssh.close();
        }

        System.out.println("BUILD ID: " + context.getBuildId());
        System.out.println("BUILD BITS: " + context.getBuildBits());
        System.out.println("Continue Mode: " + context.isContinueMode());
        checkRequirement(context);

        if (!context.isContinueMode()) {
            // Clean the logs of the last task before the snapshot below is written, so that the
            // snapshot stays.
            // runtime.log is kept only when the caller says that it writes the console output of
            // this run into
            // it (run_ha_repl.sh, through tee, before CTP starts): deleting it then loses the
            // console output of
            // the whole run. Otherwise it is of an earlier run and is removed like the other files.
            boolean keepRuntimeLog = "true".equalsIgnoreCase(System.getenv("CTP_KEEP_RUNTIME_LOG"));
            com.navercorp.cubridqa.common.CommonUtils.cleanFilesByDirectory(
                    context.getCurrentLogDir(), keepRuntimeLog ? "runtime.log" : null);
        }

        Properties props = context.getProperties();
        Set set = props.keySet();
        Log contextSnapshot =
                new Log(
                        CommonUtils.concatFile(
                                context.getCurrentLogDir(), "main_snapshot.properties"),
                        true,
                        false);
        for (Object key : set) {
            contextSnapshot.println(key + "=" + props.getProperty((String) key));
        }
        contextSnapshot.println("AUTO_TEST_BUILD_ID=" + context.getBuildId());
        contextSnapshot.println("AUTO_TEST_BUILD_BITS=" + context.getBuildBits());
        contextSnapshot.close();

        if (context.isContinueMode()) {
            context.getFeedback().onTaskContinueEvent();
        } else {
            context.getFeedback().onTaskStartEvent();
            context.getFeedback().onConvertEventStart();
            Convert c = new Convert(testRoot);
            c.convert();
            context.getFeedback().onConvertEventStop();
        }

        if (context.rebuildYn()) {
            System.out.println("============= DEPLOY STEP ==================");
            concurrentDeploy(context, envList);
            System.out.println("DONE.");
        }

        /*
         * dispatch phase
         */
        System.out.println("============= DISPATCH STEP ==================");
        Dispatch.init(context);
        context.getFeedback()
                .setTotalTestCase(
                        Dispatch.getInstance().getTbdSize(),
                        Dispatch.getInstance().getMacroSkippedSize(),
                        Dispatch.getInstance().getTempSkippedSize());
        if (context.isContinueMode() == false) {
            addSkippedTestCases(
                    context.getFeedback(),
                    Dispatch.getInstance().getMacroSkippedList(),
                    Constants.SKIP_TYPE_BY_MACRO);
            addSkippedTestCases(
                    context.getFeedback(),
                    Dispatch.getInstance().getTempSkippedList(),
                    Constants.SKIP_TYPE_BY_TEMP);
        }
        System.out.println(
                "Total: "
                        + Dispatch.getInstance().getTotalSize()
                        + ", tbd: "
                        + Dispatch.getInstance().getTbdSize()
                        + ", skipped: "
                        + (Dispatch.getInstance().getMacroSkippedSize()
                                + Dispatch.getInstance().getTempSkippedSize()));
        System.out.println("DONE.");

        /*
         * test phase
         */
        System.out.println("============= TEST STEP ==================");
        concurrentTest(context);
        context.getFeedback().onTaskStopEvent();
        System.out.println("DONE.");

        System.out.println("============= BACKUP TEST RESULTS ==================");
        backupTestResults(context);
        System.out.println("DONE.");

        System.out.println("TEST COMPLETED.");
    }

    private static void concurrentTest(Context context) throws Exception {
        ExecutorService pool;

        pool = Executors.newFixedThreadPool(context.getTestEnvList().size() * 2);

        for (final String envId : context.getTestEnvList()) {
            final Test test = new Test(context, envId);
            final TestMonitor monitor = new TestMonitor(context, test);
            pool.execute(
                    new Runnable() {
                        @Override
                        public void run() {
                            try {
                                test.runAll();
                            } catch (Exception e) {
                                e.printStackTrace();
                            } finally {
                                test.close();
                            }
                        }
                    });
            pool.execute(
                    new Runnable() {
                        @Override
                        public void run() {
                            try {
                                monitor.startMonitor();
                            } catch (Exception e) {
                                e.printStackTrace();
                            }
                        }
                    });
        }

        pool.shutdown();
        pool.awaitTermination(Integer.MAX_VALUE, TimeUnit.DAYS);
        pool = null;

        reportNotRunTestCases(context);
    }

    /**
     * A test thread takes test cases until the dispatcher has no more, so test cases are left in
     * the dispatcher only when every test thread stopped abnormally (for example, the nodes of
     * every env do not answer). Report each of them as NOK: otherwise they are in no result, and
     * the task ends with fewer test cases than it has and without any failure for them.
     */
    private static void reportNotRunTestCases(Context context) {
        String filename;
        int count = 0;
        while ((filename = Dispatch.getInstance().nextTestFile()) != null) {
            count++;
            String info = "[NOK] not run: every test thread stopped before it.";
            System.err.println(
                    "[NOK] " + filename + " (not run: every test thread stopped before it)");
            try {
                context.getFeedback()
                        .onTestCaseStopEvent(
                                filename, false, 0, info, "", false, false, Constants.SKIP_TYPE_NO);
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
        if (count > 0) {
            System.err.println(
                    "[ERROR] "
                            + count
                            + " test case(s) were not run because every test thread stopped abnormally.");
        }
    }

    private static void concurrentDeploy(final Context context, ArrayList<String> envList)
            throws InterruptedException {
        ExecutorService pool;

        pool = Executors.newFixedThreadPool(envList.size());

        for (final String envId : envList) {
            pool.execute(
                    new Runnable() {
                        Deploy deploy;

                        @Override
                        public void run() {
                            try {
                                context.getFeedback().onDeployStart(envId);
                                deploy = new Deploy(context, envId);
                                deploy.deployAll();
                                context.getFeedback().onDeployStop(envId);
                            } catch (Exception e) {
                                e.printStackTrace();
                            } finally {
                                deploy.close();
                            }
                        }
                    });
        }
        pool.shutdown();
        pool.awaitTermination(Integer.MAX_VALUE, TimeUnit.DAYS);
        pool = null;
    }

    private static void addSkippedTestCases(
            Feedback feedback, ArrayList<String> list, String skippedType) {
        if (list == null) {
            return;
        }
        for (String tc : list) {
            feedback.onTestCaseStopEvent(tc, false, -1, "", "", false, false, skippedType);
        }
    }

    private static void backupTestResults(Context context) {
        if (CommonUtils.isWindowsPlatform()) {
            return;
        }

        String backupFileName = "";
        Calendar cal = Calendar.getInstance();
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;
        int day = cal.get(Calendar.DAY_OF_MONTH);
        int hour = cal.get(Calendar.HOUR);
        int minute = cal.get(Calendar.MINUTE);
        int second = cal.get(Calendar.SECOND);
        String curTimestamp =
                year + "." + month + "." + day + "_" + hour + "." + minute + "." + second;

        backupFileName =
                "ha_repl_result_"
                        + context.getBuildId()
                        + "_"
                        + context.getBuildBits()
                        + "_"
                        + context.getFeedback().getTaskId()
                        + "_"
                        + curTimestamp
                        + ".tar.gz";
        LocalInvoker.exec(
                "mkdir -p "
                        + context.getCurrentLogDir()
                        + " >/dev/null 2>&1 ; cd "
                        + context.getCurrentLogDir()
                        + "; tar zvcPf ../"
                        + backupFileName
                        + " . "
                        + " `cat "
                        + context.getCurrentLogDir()
                        + "/test*.log | grep -E '^\\[NOK\\]' | awk '{print $2}' |sed 's/test$/*/'` ",
                false,
                true);
    }

    private static void checkRequirement(Context context) throws Exception {
        System.out.println("BEGIN TO CHECK: ");
        ArrayList<String> envList = context.getTestEnvList();
        CheckRequirement check;
        boolean pass = true;
        InstanceManager im;
        ArrayList<SSHConnect> sshList;
        for (String envId : envList) {
            im = new InstanceManager(context, envId);
            sshList = im.getAllNodeList();
            for (SSHConnect s : sshList) {
                check = new CheckRequirement(context, envId, s);
                if (!check.check()) {
                    pass = false;
                }
            }
            im.close();
        }
        if (pass) {
            System.out.println("CHECK RESULT: PASS");
        } else {
            System.out.println("CHECK RESULT: FAIL");
            System.out.println("QUIT");
            System.exit(-1);
        }
    }
}
