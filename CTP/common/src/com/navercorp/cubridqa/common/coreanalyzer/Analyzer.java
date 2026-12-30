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
package com.navercorp.cubridqa.common.coreanalyzer;

import com.navercorp.cubridqa.common.CommonUtils;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Analyzer {

    /** A frame in a call stack file: "[07] 0x000000000040a1b2: name(args) at file:line". */
    private static final Pattern CALL_STACK_FILE_FRAME =
            Pattern.compile("\\[\\d+\\] (0x[0-9a-f]+): (.+)");

    /**
     * The engine's functions that write the file, and the frame of the signal. They stand above the
     * frames of the crash.
     */
    private static final Pattern CALL_STACK_FILE_WRITER =
            Pattern.compile(
                    "(er_print_crash_callstack|crash_handler|abort_handler|cas_sig_handler|"
                            + "pl_signal_handler|__restore_rt)\\b.*");

    private String coreFilename;
    private String coreName;

    private String envHOME;
    private String envJAVA_HOME;

    private String detailStack;
    private String digestStack;
    private String processName;
    private String summary;

    public Analyzer(String coreFilename) {
        this.coreFilename = coreFilename;
        this.coreName = new File(coreFilename).getName();

        String cmd;
        String result;

        cmd = "echo $HOME";
        result = LocalInvoker.exec(cmd);
        this.envHOME = result.trim();

        cmd = "echo $JAVA_HOME";
        result = LocalInvoker.exec(cmd);
        this.envJAVA_HOME = result.trim();
    }

    public void showCoreInformation() {
        System.out.println(
                "=================================== CORE ANALYZER ===================================");
        System.out.println("\tCORE FILE   : [" + coreFilename + "]");
        System.out.println("\tHOME        : " + "[" + this.envHOME + "]");
        System.out.println("\tJAVA_HOME   : " + "[" + this.envJAVA_HOME + "]");
        System.out.println("\tPROCESS NAME: " + "[" + processName + "]");
        System.out.println("\tSUMMARY     : " + "[" + this.summary + "]");
        System.out.println("\tDETAIL STACK:");
        System.out.println("--------------------------------------------------------");
        System.out.println(this.detailStack);
        System.out.println("--------------------------------------------------------");
        System.out.println("\tSTACK DIGEST:");
        System.out.println(this.digestStack);
        System.out.println("<END>");
        System.out.println();
    }

    public String[] getCoreFullStack() {
        String[] result = new String[3];
        result[0] = this.summary;
        result[1] = this.detailStack;
        result[2] = this.processName;
        return result;
    }

    public void analyze(boolean fullStack) throws Exception {

        if (coreName.endsWith(".coredump")) {
            readCallStackFile();
            return;
        }

        String cmd;
        String result;

        String processName = null;

        try {
            cmd = "file " + coreFilename;
            result = LocalInvoker.exec(cmd);
            processName = extractCoreProcessNameFromFile(result);
        } catch (Exception e) {
        }

        if (processName == null) {
            try {
                cmd =
                        "gdb "
                                + coreFilename
                                + " -ex 'quit' 2>/dev/null | grep 'Core was generated by'";
                result = LocalInvoker.exec(cmd);
                processName = extractCoreProcessNameFromGdb(result);
            } catch (Exception e) {
            }
        }

        if (processName == null) {
            throw new Exception("Fail to extract process name from " + coreName);
        }

        this.processName = processName;

        cmd =
                "gdb `which "
                        + processName
                        + "` "
                        + coreFilename
                        + " <<EOF"
                        + Constants.LINE_SEPARATOR;
        if (fullStack) {
            cmd += "bt full" + Constants.LINE_SEPARATOR;
        } else {
            cmd += "where" + Constants.LINE_SEPARATOR;
        }
        cmd += "EOF";

        result = LocalInvoker.exec(cmd);

        this.detailStack = extractCoreStack(result).trim();
        String[] info = extractCoreStackDigest(this.detailStack);
        this.summary = info[0];
        this.digestStack = info[1];
    }

    /**
     * Reads $CUBRID/log/coredump/*.coredump, the call stack that a crashing process writes itself
     * (CUBRID 11.4 and later). The frames get the form and the numbers of gdb, so that the summary
     * and the digest are those of a core file.
     */
    private void readCallStackFile() throws Exception {
        String processInfo = "process info :";
        StringBuilder stack = new StringBuilder();
        int index = 0;

        // "cub_pl_20261228134352.598.coredump"; the file is empty until the process has written it
        this.processName =
                extractCoreProcessName(coreName.replaceFirst("_[\\d.]+\\.coredump$", ""));
        for (String line :
                Files.readAllLines(Paths.get(coreFilename), StandardCharsets.ISO_8859_1)) {
            Matcher frame = CALL_STACK_FILE_FRAME.matcher(line);
            if (line.startsWith(processInfo)) {
                this.processName =
                        extractCoreProcessName(line.substring(processInfo.length()).trim());
            } else if (frame.matches()
                    && CALL_STACK_FILE_WRITER.matcher(frame.group(2)).matches()) {
                stack.setLength(0);
                index = 0;
            } else if (frame.matches()) {
                stack.append("#" + index++ + "  " + frame.group(1) + " in ");
                stack.append(frame.group(2).replaceFirst("\\(", " (")).append("\n");
            } else {
                stack.append(line).append("\n");
            }
        }

        this.detailStack = stack.toString().trim();
        String[] info = extractCoreStackDigest(this.detailStack);
        this.summary = info[0];
        this.digestStack = info[1];
    }

    private static String extractCoreProcessNameFromFile(String desc) {
        // core.27788: ELF 64-bit LSB core file AMD x86-64, version 1 (SYSV),
        // SVR4-style, from 'cub_server'
        int p1 = desc.indexOf("from '");

        if (p1 == -1) {
            return null;
        }

        int p2 = desc.indexOf("'", p1 + 6);

        String keywords = (p2 == -1) ? desc.substring(p1 + 6) : desc.substring(p1 + 6, p2);

        return extractCoreProcessName(keywords);
    }

    private static String extractCoreProcessNameFromGdb(String desc) {
        // Core was generated by `cub_server testdb'.
        int p1 = desc.indexOf("by `");

        if (p1 == -1) {
            return null;
        }

        int p2 = desc.indexOf("'", p1 + 4);

        String keywords = (p2 == -1) ? desc.substring(p1 + 4) : desc.substring(p1 + 4, p2);

        return extractCoreProcessName(keywords);
    }

    private static String extractCoreProcessName(String keywords) {
        if (keywords.indexOf("cub_cas") != -1) {
            return "cub_cas";
        } else if (keywords.indexOf("cub_server") != -1) {
            return "cub_server";
        } else if (keywords.indexOf("cubrid ") != -1) {
            if ((keywords.indexOf(" service") != -1)
                    || (keywords.indexOf(" server") != -1)
                    || (keywords.indexOf(" broker") != -1)
                    || (keywords.indexOf(" manager") != -1)
                    || (keywords.indexOf(" heartbeat") != -1)
                    || (keywords.indexOf(" hb") != -1)) {
                return "cubrid";
            } else {
                return "cub_admin";
            }

        } else if (keywords.indexOf("csql") != -1) {
            return "csql";
        } else {
            return keywords.split(" ")[0].trim();
        }
    }

    private String extractCoreStack(String desc) {
        String searchKey = "(gdb)";
        int p1 = desc.lastIndexOf(searchKey);
        int p2 = desc.lastIndexOf(searchKey, p1 - 1);
        if (p1 == -1 || p2 == -1 || p1 <= p2) {
            return null;
        }

        String stack = desc.substring(p2 + searchKey.length(), p1).trim();
        return stack;
    }

    public static String[] extractCoreStackDigest(String detailStack) throws Exception {
        String[] result = new String[2];

        ArrayList<StackItem> itemList = extractStackItems(detailStack);
        StringBuilder digests = new StringBuilder();
        String excludedMethods = ",er_log,er_set_internal,abort_handler,er_set,";
        for (StackItem s : itemList) {
            digests.append(s.getDigest()).append("\n");
            if (CommonUtils.isEmpty(result[0])) {
                if (s.getOriFileCodes().startsWith("src/")) {
                    if (excludedMethods.indexOf("," + s.getMethodCodes().trim() + ",") == -1) {
                        result[0] =
                                "Core dumped in "
                                        + s.getMethodCodes()
                                        + " at "
                                        + s.getOriFileCodes();
                    }
                }
            }
        }

        result[1] = digests.toString().trim();
        return result;
    }

    private static ArrayList<StackItem> extractStackItems(String detailStack) throws Exception {
        ArrayList<StackItem> list = new ArrayList<StackItem>();

        int index = 0;
        int itemStartPos = 0, itemEndPos = 0;

        String itemText;
        String methodCodes, oriFileCodes, fileCodes;
        StackItem item;
        String[] arr;
        while (true) {
            itemStartPos = detailStack.indexOf("#" + index, itemEndPos);
            if (itemStartPos == -1) {
                break;
            }

            itemEndPos = detailStack.indexOf("#" + (index + 1), itemStartPos);
            if (itemEndPos == -1) {
                itemEndPos = detailStack.length();
            }

            itemText = detailStack.substring(itemStartPos, itemEndPos).trim();
            itemText = CommonUtil.replace(itemText, "\t", " ");
            itemText = CommonUtil.replace(itemText, "\n", " ");
            itemText = CommonUtil.replace(itemText, "\r", " ");
            itemText = CommonUtil.removeMoreBlanks(itemText).trim();

            arr = itemText.split(" ");

            if (arr != null && arr.length > 0) {

                if (arr[1].startsWith("0x") == false) {
                    methodCodes = arr[1];
                } else {
                    methodCodes = arr[3];
                }

                int prefixIndexForFileCodes = getFileCodesPrefixIndex(arr);
                if (prefixIndexForFileCodes != -1) {
                    oriFileCodes = arr[prefixIndexForFileCodes + 1];
                } else {
                    oriFileCodes = "";
                }

                methodCodes = refineMethodCodes(methodCodes);
                fileCodes = refineFileCodes(oriFileCodes);
                int p = oriFileCodes.lastIndexOf("src/");
                if (p != -1) {
                    oriFileCodes = oriFileCodes.substring(p);
                }
                item = new StackItem(index, methodCodes, fileCodes, oriFileCodes);
                list.add(item);
            }

            index++;
        }

        return list;
    }

    private static int getFileCodesPrefixIndex(String[] arr) {
        String s;
        for (int i = 0; i < arr.length; i++) {
            s = arr[i].trim();
            if (s.equals("at") || s.equals("from")) {
                return i;
            }
        }
        return -1;
    }

    private static String refineMethodCodes(String desc) {
        return desc;
    }

    private static String refineFileCodes(String desc) {
        String result;
        int p = desc.lastIndexOf(":");
        if (p == -1) {
            result = desc;
        } else {
            result = desc.substring(0, p);
        }

        result = result.trim();
        if (result.equals("")) {
            return "<UNKNOWN>";
        }

        // result = CommonUtil.replace(result, envJAVA_HOME, "$JAVA_HOME");
        // result = CommonUtil.replace(result, envHOME, "$HOME");

        p = result.lastIndexOf("/src/");
        if (p == -1) {
            result = "<EXTERNAL LIBRARY>";
        } else {
            result = result.substring(p + 1);
        }

        return result;
    }

    public String getProcessName() {
        return this.processName;
    }

    public String getDetailStack() {
        return this.detailStack;
    }

    public String getDigestStack() {
        return this.digestStack;
    }
}
