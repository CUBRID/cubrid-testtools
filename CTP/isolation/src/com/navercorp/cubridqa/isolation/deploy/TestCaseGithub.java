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
package com.navercorp.cubridqa.isolation.deploy;

import com.navercorp.cubridqa.common.CommonUtils;
import com.navercorp.cubridqa.common.ConfigParameterConstants;
import com.navercorp.cubridqa.isolation.Constants;
import com.navercorp.cubridqa.isolation.Context;
import com.navercorp.cubridqa.isolation.IsolationHelper;
import com.navercorp.cubridqa.isolation.IsolationScriptInput;
import com.navercorp.cubridqa.shell.common.SSHConnect;
import java.util.Map;

public class TestCaseGithub {

    Context context;
    SSHConnect ssh;
    String currEnvId;
    String envIdentify;

    public TestCaseGithub(Context context, String currEnvId) throws Exception {
        this.context = context;
        this.currEnvId = currEnvId;
        envIdentify =
                "EnvId="
                        + currEnvId
                        + "["
                        + IsolationHelper.getTestNodeTitle(context, currEnvId)
                        + "]";
        this.ssh = IsolationHelper.createTestNodeConnect(context, currEnvId);
    }

    public boolean update() {
        context.getFeedback().onTestCaseUpdateStart(envIdentify);
        if (!doUpdate()) {
            return false;
        }
        context.getFeedback().onTestCaseUpdateStop(envIdentify);
        return true;
    }

    public boolean doUpdate() {
        boolean isSucc = true;
        boolean needUpdateScenario = context.shouldUpdateTestCase();
        cleanProcess();

        IsolationScriptInput scripts = new IsolationScriptInput();

        scripts.addCommand("cd ");
        scripts.addCommand("cd ${CTP_HOME}/common/script");

        String ctpBranchName = System.getenv(ConfigParameterConstants.CTP_BRANCH_NAME);
        if (!CommonUtils.isEmpty(ctpBranchName)) {
            scripts.addCommand("export CTP_BRANCH_NAME=" + ctpBranchName);
        }

        if (context.isExecuteAtLocal()) {
            scripts.addCommand("echo 'SKIP CTP UPDATE FOR LOCAL TEST!'");
            scripts.addCommand("export CTP_SKIP_UPDATE=1");
        } else {
            String skipUpgrade = System.getenv(ConfigParameterConstants.CTP_SKIP_UPDATE);
            if (!CommonUtils.isEmpty(ctpBranchName)) {
                scripts.addCommand("export CTP_SKIP_UPDATE=" + skipUpgrade);
            }
        }

        scripts.addCommand("chmod u+x upgrade.sh");
        scripts.addCommand("./upgrade.sh");
        if (needUpdateScenario) {
            scripts.addCommand("cd ");
            for (Map.Entry<String, String> env : System.getenv().entrySet()) {
                if (env.getKey().startsWith("TC_PIN_")) {
                    scripts.addCommand("export " + env.getKey() + "=" + env.getValue());
                }
            }
            scripts.addCommand(
                    "run_git_update -f "
                            + context.getTestCaseRoot()
                            + " -b "
                            + context.getTestCaseBranch()
                            + " 2>&1");
        }
        scripts.addCommand("cd ${CTP_HOME}/isolation/ctltool");
        scripts.addCommand("chmod u+x *.sh");

        scripts.addCommand("echo Above EnvId is " + this.currEnvId);
        String result;
        try {
            result = ssh.execute(scripts);
            if (needUpdateScenario) {
                // run_git_update prints this line only after the checkout succeeds; an old CTP
                // never prints it
                isSucc = result != null && result.indexOf("[checkout] ") != -1;
            } else if (!com.navercorp.cubridqa.common.CommonUtils.isEmpty(result)
                    && result.indexOf("ERROR") != -1) {
                isSucc = false;
            }
            System.out.println(result);
        } catch (Exception e) {
            isSucc = false;
            System.out.print("[ERROR] " + e.getMessage());
        }

        if (needUpdateScenario) {
            if (isSucc) {
                System.out.println("TEST CASE UPDATE COMPLETE!");
            } else {
                System.out.println("TEST CASE UPDATE FAIL!");
            }
        } else {
            System.out.println("SKIP TEST CASE UPDATE!");
        }

        return isSucc;
    }

    public void cleanProcess() {
        if (this.context.isWindows()) {
            cleanProcess_windows();
        } else {
            cleanProcess_linux();
        }
    }

    private void cleanProcess_linux() {
        IsolationScriptInput scripts = new IsolationScriptInput();
        scripts.addCommand(Constants.LIN_KILL_PROCESS);
        try {
            ssh.execute(scripts);
        } catch (Exception e) {
        }
    }

    private void cleanProcess_windows() {
        IsolationScriptInput scripts = new IsolationScriptInput();
        scripts.addCommand(Constants.WIN_KILL_PROCESS);

        try {
            ssh.execute(scripts);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void close() {
        ssh.close();
    }
}
