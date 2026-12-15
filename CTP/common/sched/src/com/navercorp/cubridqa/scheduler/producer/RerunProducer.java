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
package com.navercorp.cubridqa.scheduler.producer;

import com.navercorp.cubridqa.scheduler.common.CommonUtils;
import com.navercorp.cubridqa.scheduler.common.Constants;
import com.navercorp.cubridqa.scheduler.common.Message;
import java.io.File;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import javax.jms.DeliveryMode;
import javax.jms.MessageProducer;
import javax.jms.Session;
import javax.jms.TextMessage;
import org.apache.activemq.ActiveMQConnectionFactory;

/**
 * Producer side of the QAHome failed-case rerun (CUBRIDQA-1631).
 *
 * <p>QAHome writes a rerun request as a {@code REQUESTED} row of {@code verify_rerun_batch} in
 * qaresu. This loop claims each one, finds the message that started the original run in {@code
 * msg_sended} (the run's own message when the run recorded it, else the one consumed last before
 * the run ended), and sends a clone of it - same build package, build type, testcase branch and
 * {@code MKEY_*} keys - to {@code RERUN_<original queue>} with {@code BUILD_GENERATE_MSG_WAY=RERUN}
 * and the {@code MKEY_RERUN_*} keys the consumer's {@code run_rerun.sh} needs. The consumers of the
 * original queue poll that rerun queue before their regular ones.
 *
 * <p>The batch token is made here when the batch is claimed: the message carries it, qaresu keeps
 * only its SHA-256 (QAHome compares against that), and the msg_sended copy has it masked.
 *
 * <p>The {@code RERUN_} prefix (not a suffix) keeps rerun messages out of QAHome's {@code queue_id
 * like 'QUEUE_CUBRID_QA%'} elapsed-time totals.
 *
 * <pre>
 * Usage: RerunProducer [--once] [--dry-run]
 *   --once     one pass, then exit (cron)
 *   --dry-run  print the messages that would be sent; change nothing
 * Keys (conf/common.conf, producer.conf or rerun.conf): qahome_db_*, activemq_*, build.repository.root,
 *   rerun.poll.interval.seconds (60), rerun.queue.prefix (RERUN_), rerun.batch.limit (20),
 *   rerun.queue.exclude (MEMORY_LEAK,CODE_COVERAGE: queues whose runs are not the functional run of a category),
 *   rerun.message.ttl.hours (24: an unconsumed rerun message leaves the queue; keep it at QAHome's rerun.timeout.hours)
 * </pre>
 */
public class RerunProducer {

    static final String WAY_RERUN = "RERUN";
    static final String KEY_BATCH_ID = "MKEY_RERUN_BATCH_ID";
    static final String KEY_TOKEN = "MKEY_RERUN_TOKEN";
    static final String KEY_FEEDBACK_URL = "MKEY_RERUN_FEEDBACK_URL";
    static final String KEY_LOG_DIR = "MKEY_RERUN_LOG_DIR";
    static final String KEY_CASE_COUNT = "MKEY_RERUN_CASE_COUNT";
    /**
     * Set for a pull request rerun: the consumer runs the cases from this ref of the testcase
     * repository.
     */
    static final String KEY_TC_REF = "MKEY_RERUN_TC_REF";
    /**
     * The commit QAHome knows on that ref; the consumer refuses a ref that no longer contains it.
     */
    static final String KEY_TC_SHA = "MKEY_RERUN_TC_SHA";
    /**
     * Set (Y) for a fix rerun: the consumer fetches the fix's files from QAHome (rerunFiles) and
     * writes them over the testcases at KEY_TC_SHA (on KEY_TC_REF when the fix was made on a pull
     * request) before it runs the cases.
     */
    static final String KEY_FIX = "MKEY_RERUN_FIX";
    /** verify_rerun_batch.scope of a fix rerun (QAHome's AI fix page). */
    static final String SCOPE_FIX = "FIX";

    private static final int MAX_MSG_CONT = 4096;
    /**
     * Unusable candidates read before giving up: a reference build has tens of thousands of
     * messages.
     */
    private static final int MAX_UNUSABLE_CANDIDATES = 200;

    private static final int MAX_ERROR = 2000;
    /**
     * Keys a consumer needs to take the message (start_consumer.sh hasTestBuild) and the runners to
     * run it.
     */
    private static final String[] REQUIRED_KEYS = {
        Constants.MSG_BUILD_ID,
        Constants.MSG_BUILD_SCENARIOS,
        "BUILD_SVN_BRANCH",
        Constants.MSG_BUILD_URLS,
        "BUILD_SCENARIO_BRANCH_GIT"
    };
    /** Only these keys are cloned: every one becomes an environment variable on the consumer. */
    private static final Pattern CLONED_KEY = Pattern.compile("(BUILD|MKEY|MSG|COMPAT)_[A-Z0-9_]*");
    /**
     * Values are exported by sched/init.sh with unquoted word splitting and pasted into the shell
     * harness's {@code export K="v"} lines, so only characters that are inert in both pass (all of
     * today's values do).
     */
    private static final Pattern SAFE_VALUE = Pattern.compile("[A-Za-z0-9._:/@%+,=~{}!-]*");

    private static final Pattern MSG_ID = Pattern.compile("\\d{6}-\\d{6}-\\d{3}-\\d{6}");
    /**
     * A JDBC or CCI compat category, one per version of the other build: jdbc_sql_11.2_D,
     * jdbc_medium_10.2_S64, cci_shell_11.3_S64 (CUBRIDQA-1753). Its run's message is stored under
     * the scenario of its queue, not under the category: the SERVER_64 queues' compat_jdbc_S64 /
     * compat_cci_S64 messages carry the _D / _D64 categories and the DRIVER queues' compat_jdbc_D /
     * compat_cci_D64 messages the _S64 ones, each naming its category in COMPAT_TEST_CATAGORY.
     */
    private static final Pattern JDBC_COMPAT_CATEGORY =
            Pattern.compile("jdbc_(sql|medium)(_ext)?_[0-9]+(\\.[0-9]+)*_(D|S64)");

    private static final Pattern CCI_COMPAT_CATEGORY =
            Pattern.compile("cci_shell_[0-9]+(\\.[0-9]+)*_(D64|S64)");

    private static final List<String> JDBC_COMPAT_SCENARIOS =
            java.util.Collections.unmodifiableList(
                    java.util.Arrays.asList("compat_jdbc_D", "compat_jdbc_S64"));

    private static final List<String> CCI_COMPAT_SCENARIOS =
            java.util.Collections.unmodifiableList(
                    java.util.Arrays.asList("compat_cci_D64", "compat_cci_S64"));
    private static final Pattern TC_REF = Pattern.compile("refs/pull/[1-9][0-9]*/head");
    private static final Pattern TC_SHA = Pattern.compile("[0-9a-f]{40}");
    /**
     * The msg_sended column where the consumer records the TC pin sched/init.sh read for the
     * message (CUBRIDQA-1735): its {@code TC_PIN_<NAME>:<value>} lines, as init.sh appends them to
     * the message file. A normal rerun sends them on as message keys, and init.sh does not read the
     * pin table again when the message has {@code TC_PIN_BRANCH} (CUBRIDQA-1797).
     */
    static final String TC_PIN_COLUMN = "tc_pin";
    /** init.sh exports only these; a branch name keeps its "/". */
    private static final Pattern TC_PIN_LINE =
            Pattern.compile("(TC_PIN_[A-Z_]+):([A-Za-z0-9._:/-]+)");

    /** A row of the pin table (follow, final), or the branch head the consumer took (head). */
    private static final Pattern TC_PIN_STATE = Pattern.compile("follow|final|head");

    private static final String TC_PIN_COMPAT = "TC_PIN_COMPAT_";
    // what run_rerun.sh accepts; a consumer drops any other message without telling QAHome
    private static final Pattern FEEDBACK_URL = Pattern.compile("https?://[A-Za-z0-9._:/-]+");
    private static final Pattern LOG_DIR = Pattern.compile("[A-Za-z0-9._/-]+");
    private static final Pattern SECRET_KEY = Pattern.compile(".*(PWD|PASSWORD|PASSWD|TOKEN).*");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Configure conf;
    private final boolean dryRun;
    private final String queuePrefix;
    private final int batchLimit;
    private final String[] excludedQueueParts;
    private final long messageTtlMillis;

    public RerunProducer(Configure conf, boolean dryRun) {
        this.conf = conf;
        this.dryRun = dryRun;
        this.queuePrefix = conf.getProperty("rerun.queue.prefix", "RERUN_").trim();
        this.batchLimit = Math.max(1, toInt(conf.getProperty("rerun.batch.limit"), 20));
        this.excludedQueueParts =
                conf.getProperty("rerun.queue.exclude", "MEMORY_LEAK,CODE_COVERAGE")
                        .trim()
                        .toUpperCase()
                        .split("\\s*,\\s*");
        this.messageTtlMillis =
                Math.max(1, toInt(conf.getProperty("rerun.message.ttl.hours"), 24)) * 3600000L;
    }

    public static void main(String[] args) throws Exception {
        boolean once = false;
        boolean dryRun = false;
        for (String arg : args) {
            if ("--once".equals(arg)) {
                once = true;
            } else if ("--dry-run".equals(arg)) {
                dryRun = true;
            } else {
                System.out.println("Usage: RerunProducer [--once] [--dry-run]");
                return;
            }
        }
        Configure conf = new Configure("rerun.conf");
        RerunProducer producer = new RerunProducer(conf, dryRun);
        int intervalSeconds =
                Math.max(5, toInt(conf.getProperty("rerun.poll.interval.seconds"), 60));
        log(
                "RerunProducer started"
                        + (dryRun ? " (dry run)" : "")
                        + (once ? ", one pass" : ", every " + intervalSeconds + "s")
                        + ", queue prefix "
                        + producer.queuePrefix
                        + ", at most "
                        + producer.batchLimit
                        + " requests per pass");
        while (true) {
            boolean ok = true;
            try {
                // a request closed as an error fails the pass too, so a --once run from cron sees
                // it
                ok = producer.runOnce() == 0;
            } catch (Exception e) {
                ok = false;
                log("pass failed: " + e);
                e.printStackTrace();
            }
            if (once) {
                System.exit(ok ? 0 : 1);
            }
            Thread.sleep(intervalSeconds * 1000L);
        }
    }

    /**
     * One pass over the waiting requests; returns how many of them failed (closed as an error, or
     * would be).
     */
    public int runOnce() throws Exception {
        Connection db =
                DriverManager.getConnection(
                        conf.getProperty("qahome_db_url"),
                        conf.getProperty("qahome_db_user"),
                        conf.getProperty("qahome_db_pwd"));
        int failed = 0;
        try {
            List<Batch> batches = findRequestedBatches(db);
            if (batches.isEmpty()) {
                return 0;
            }
            // Connect first: with the broker down nothing is claimed, so no batch is left half
            // sent.
            javax.jms.Connection broker = dryRun ? null : openBroker();
            try {
                for (Batch batch : batches) {
                    batch.token = newToken();
                    if (!dryRun && !claim(db, batch)) {
                        continue; // another producer took it, or it was cancelled
                    }
                    try {
                        send(db, broker, batch);
                    } catch (Exception e) {
                        // send() throws only before the message is committed to the queue
                        String reason = e.getMessage() == null ? e.toString() : e.getMessage();
                        log("batch " + batch.id + " failed: " + reason);
                        failed++;
                        if (!dryRun) {
                            fail(db, batch.id, reason);
                        }
                    }
                }
            } finally {
                if (broker != null) {
                    broker.close();
                }
            }
        } finally {
            db.close();
        }
        return failed;
    }

    private void send(Connection db, javax.jms.Connection broker, Batch batch) throws Exception {
        if (batch.tcRef != null && !TC_REF.matcher(batch.tcRef).matches()) {
            throw new IllegalStateException(
                    "Unsupported testcase ref " + batch.tcRef + " (refs/pull/<number>/head only).");
        }
        if (batch.tcRef != null
                && (batch.tcSha == null || !TC_SHA.matcher(batch.tcSha).matches())) {
            // a pull request number alone could name a pull request of another testcase repository
            throw new IllegalStateException(
                    "A pull request rerun needs the commit QAHome knows on " + batch.tcRef + ".");
        }
        boolean fix = SCOPE_FIX.equals(batch.scope);
        if (fix && (batch.tcSha == null || !TC_SHA.matcher(batch.tcSha).matches())) {
            throw new IllegalStateException(
                    "Rerunning a fix needs the testcase commit QAHome pinned.");
        }
        if (!fix && batch.tcSha != null && batch.tcRef == null) {
            throw new IllegalStateException("A testcase commit without a pull request ref.");
        }
        checkConsumerValues(batch);
        Original original = findOriginalMessage(db, batch);
        checkBuildPackage(original.props);
        // A normal rerun takes the testcases the original run took: the TC pin its consumer
        // recorded, not a new read of the pin table, whose follow row may have moved since
        // (CUBRIDQA-1797). A pull request or fix rerun checks out its own commit, as before.
        Properties tcPin = new Properties();
        if (batch.tcRef == null && !fix) {
            tcPin = tcPinKeys(recordedTcPin(db, original), original.props);
            if (tcPin.isEmpty()) {
                log(
                        "batch "
                                + batch.id
                                + ": no TC pin recorded for "
                                + original.msgId
                                + " ("
                                + original.how
                                + "), so the consumer decides the testcases again");
            } else if (!original.own) {
                log(
                        "batch "
                                + batch.id
                                + ": the TC pin is that of "
                                + original.msgId
                                + " ("
                                + original.how
                                + "), not of a message the run recorded");
            }
        }

        String queue = queuePrefix + original.queue;
        Message message =
                new Message(
                        queue,
                        (fix
                                        ? "Rerun with fix files of "
                                        : batch.tcRef == null
                                                ? "Rerun of failed "
                                                : "Rerun with " + batch.tcRef + " of ")
                                + batch.category
                                + " cases of build "
                                + batch.buildId
                                + " requested from QAHome");
        message.putAll(original.props);
        message.putAll(tcPin);
        message.setProperty(Constants.MSG_BUILD_GENERATE_MSG_WAY, WAY_RERUN);
        message.setProperty(
                Constants.MSG_BUILD_SEND_TIME, String.valueOf(System.currentTimeMillis()));
        message.setProperty(Constants.MSG_BUILD_SEND_DELAY, "0");
        message.setProperty(KEY_BATCH_ID, String.valueOf(batch.id));
        message.setProperty(KEY_TOKEN, batch.token);
        message.setProperty(KEY_FEEDBACK_URL, batch.feedbackUrl);
        message.setProperty(KEY_LOG_DIR, batch.logDir);
        message.setProperty(KEY_CASE_COUNT, String.valueOf(batch.caseCount));
        if (batch.tcRef != null) {
            message.setProperty(KEY_TC_REF, batch.tcRef);
        }
        if (batch.tcSha != null) {
            message.setProperty(KEY_TC_SHA, batch.tcSha);
        }
        if (fix) {
            message.setProperty(KEY_FIX, "Y");
        }
        message.setPriority(4);
        for (Object key : message.getPropertyKeys()) {
            String value = message.getProperty((String) key);
            if (value != null && !SAFE_VALUE.matcher(value).matches()) {
                // the key only: the value may be a secret and this text is shown in QAHome
                throw new IllegalStateException(
                        "Message key "
                                + key
                                + " has a value with characters a consumer shell could"
                                + " interpret (blanks, quotes, $, `, ;, |, &, <, >, parentheses or wildcards).");
            }
        }

        if (dryRun) {
            log(
                    "[dry-run] batch "
                            + batch.id
                            + " ("
                            + batch.caseCount
                            + " cases) would go to "
                            + queue
                            + ", cloned from "
                            + original.msgId
                            + " ("
                            + original.how
                            + "):"
                            + Constants.LINE_SEPARATOR
                            + masked(message));
            return;
        }
        sendToQueue(broker, message);
        // On the queue now: bookkeeping failures below are logged, never turned into a batch error.
        saveMsgSended(db, message, batch.token);
        try {
            if (!markSent(db, batch.id, queue, message.getMsgId(), original.msgId)) {
                log(
                        "batch "
                                + batch.id
                                + " was sent as "
                                + message.getMsgId()
                                + " but is no longer waiting for it (cancelled?)");
            }
        } catch (SQLException e) {
            log(
                    "batch "
                            + batch.id
                            + " was sent as "
                            + message.getMsgId()
                            + " but could not be marked SENT: "
                            + e);
        }
        log(
                "batch "
                        + batch.id
                        + " ("
                        + batch.caseCount
                        + " cases) sent to "
                        + queue
                        + " as "
                        + message.getMsgId()
                        + ", cloned from "
                        + original.msgId
                        + " ("
                        + original.how
                        + ")");
    }

    /**
     * The feedback URL and log directory as run_rerun.sh accepts them. A consumer would drop the
     * message and the request would wait for QAHome's queue timeout, so a QAHome setting it cannot
     * use fails the request now.
     */
    static void checkConsumerValues(Batch batch) {
        if (batch.feedbackUrl == null || !FEEDBACK_URL.matcher(batch.feedbackUrl).matches()) {
            throw new IllegalStateException(
                    "QAHome's rerun.feedback.url ("
                            + batch.feedbackUrl
                            + ") is not a plain http(s) URL a consumer accepts (letters, digits and . _ : / -).");
        }
        if (batch.logDir != null
                && batch.logDir.length() > 0
                && (!LOG_DIR.matcher(batch.logDir).matches() || batch.logDir.indexOf("..") >= 0)) {
            throw new IllegalStateException(
                    "QAHome's rerun.log.upload.dir ("
                            + batch.logDir
                            + ") is not a plain path a consumer accepts (letters, digits and . _ / -, no ..).");
        }
    }

    /** The message text with the token and every password-like key masked, for logs. */
    private static String masked(Message message) {
        StringBuilder text = new StringBuilder();
        for (String line : message.toString().split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && SECRET_KEY.matcher(line.substring(0, eq).trim()).matches()) {
                line = line.substring(0, eq + 1) + "<masked>";
            }
            text.append(line).append(Constants.LINE_SEPARATOR);
        }
        return text.toString();
    }

    static String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return hex(bytes);
    }

    static String sha256Hex(String value) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes("UTF-8")));
    }

    private static String hex(byte[] bytes) {
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) {
            hex.append(String.format("%02x", Integer.valueOf(b & 0xff)));
        }
        return hex.toString();
    }

    private List<Batch> findRequestedBatches(Connection db) throws SQLException {
        List<Batch> batches = new ArrayList<Batch>();
        PreparedStatement ps =
                db.prepareStatement(
                        "SELECT b.id, b.build_id, b.sce_cat, b.env_os, b.verify_main_id, b.feedback_url, b.log_dir,"
                                + " (SELECT count(*) FROM verify_rerun r WHERE r.batch_id = b.id), b.src_tb, b.src_id, b.tc_ref, b.tc_sha,"
                                + " b.scope"
                                + " FROM verify_rerun_batch b WHERE b.status = 'REQUESTED'");
        try {
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                Batch batch = new Batch();
                batch.id = rs.getInt(1);
                batch.buildId = rs.getString(2);
                batch.category = rs.getString(3);
                batch.os = rs.getString(4);
                batch.verifyMainId = rs.getInt(5);
                batch.feedbackUrl = rs.getString(6);
                batch.logDir = rs.getString(7);
                batch.caseCount = rs.getInt(8);
                batch.srcTb = rs.getString(9);
                batch.srcId = rs.getInt(10);
                batch.tcRef = emptyToNull(rs.getString(11));
                batch.tcSha = emptyToNull(rs.getString(12));
                batch.scope = rs.getString(13);
                batches.add(batch);
            }
            rs.close();
        } finally {
            ps.close();
        }
        // Oldest first, at most rerun.batch.limit per pass (sorted here: no ORDER BY on the server
        // side).
        java.util.Collections.sort(
                batches,
                new java.util.Comparator<Batch>() {
                    public int compare(Batch a, Batch b) {
                        return a.id - b.id;
                    }
                });
        return batches.size() > batchLimit ? batches.subList(0, batchLimit) : batches;
    }

    /**
     * Claim a batch and store the SHA-256 of its new token, which QAHome checks the consumer's
     * calls against.
     */
    private boolean claim(Connection db, Batch batch) throws Exception {
        PreparedStatement ps =
                db.prepareStatement(
                        "UPDATE verify_rerun_batch SET status = 'SENDING', token = ? WHERE id = ? AND status = 'REQUESTED'");
        try {
            ps.setString(1, sha256Hex(batch.token));
            ps.setInt(2, batch.id);
            return ps.executeUpdate() == 1;
        } finally {
            ps.close();
        }
    }

    /**
     * The message that started the run being rerun. Candidates: messages of this build and category
     * that are not a rerun, not filtered out, not a coverage build, not on a queue that reuses the
     * category name for another purpose (memory-leak runs send "medium" too), and complete enough
     * to clone. Preference:
     *
     * <ol>
     *   <li>the run's own message, when the run recorded it ({@code resultstat.qacomment} for the
     *       sql family, the main table's {@code msg_id} for shell, isolation, ha_repl and
     *       cdc_repl);
     *   <li>the message consumed last before the run ended ({@code verify_main.test_time}): a
     *       resent message started later belongs to a later run;
     *   <li>the newest consumed message, then the newest one.
     * </ol>
     *
     * No ORDER BY: sorting on id would let CUBRID walk the primary key instead of
     * idx_msg_sended_build_id_queue_id. The run's own message is read by its indexed msg_id, and
     * the other candidates are ranked before any message text is read: a reference build such as
     * 10.1.3.7765 (sql_ext, compat) has tens of thousands of messages.
     */
    private Original findOriginalMessage(Connection db, Batch batch) throws SQLException {
        String platform = platformOfOs(batch.os);
        String runMsgId = runMessageId(db, batch);
        if (runMsgId != null) {
            Original own = messageByMsgId(db, batch, runMsgId, platform);
            if (own != null) {
                own.how = "the run's own message";
                own.own = true;
                return own;
            }
        }

        List<Original> candidates = new ArrayList<Original>();
        List<String> scenarios = messageScenariosOf(batch.category);
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < scenarios.size(); i++) {
            in.append(i == 0 ? "?" : ", ?");
        }
        PreparedStatement ps =
                db.prepareStatement(
                        "SELECT id, msg_id, queue_id, build_type, consume_flag, consume_start_time"
                                + " FROM msg_sended WHERE build_id = ? AND build_scenarios IN ("
                                + in
                                + ") AND is_filtered_out = 'N' AND build_generate_msg_way <> ?");
        try {
            int n = 1;
            ps.setString(n++, batch.buildId);
            for (String scenario : scenarios) {
                ps.setString(n++, scenario);
            }
            ps.setString(n, WAY_RERUN);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                String queue = rs.getString(3);
                if (!isCandidateQueue(queue, rs.getString(4), platform)) {
                    continue;
                }
                Original candidate = new Original();
                candidate.id = rs.getInt(1);
                candidate.msgId = rs.getString(2);
                candidate.queue = queue;
                candidate.consumed = "FINISHED".equalsIgnoreCase(rs.getString(5));
                candidate.consumeStart = rs.getTimestamp(6);
                candidates.add(candidate);
            }
            rs.close();
        } finally {
            ps.close();
        }

        // preference order, then the first one whose message can be cloned
        final Timestamp runEnd = runTime(db, batch);
        List<Original> beforeEnd = new ArrayList<Original>();
        List<Original> others = new ArrayList<Original>();
        for (Original candidate : candidates) {
            if (runEnd != null
                    && candidate.consumeStart != null
                    && !candidate.consumeStart.after(runEnd)) {
                candidate.how = "consumed last before the run ended";
                beforeEnd.add(candidate);
            } else {
                candidate.how = candidate.consumed ? "newest consumed message" : "newest message";
                others.add(candidate);
            }
        }
        java.util.Collections.sort(
                beforeEnd,
                new java.util.Comparator<Original>() {
                    public int compare(Original a, Original b) {
                        return b.consumeStart.compareTo(a.consumeStart);
                    }
                });
        java.util.Collections.sort(
                others,
                new java.util.Comparator<Original>() {
                    public int compare(Original a, Original b) {
                        if (a.consumed != b.consumed) {
                            return a.consumed ? -1 : 1;
                        }
                        return b.id - a.id;
                    }
                });
        beforeEnd.addAll(others);
        int unusable = 0;
        PreparedStatement content =
                db.prepareStatement("SELECT msg_cont FROM msg_sended WHERE id = ?");
        try {
            for (Original candidate : beforeEnd) {
                if (runMsgId != null && runMsgId.equals(candidate.msgId)) {
                    continue; // read above, and it could not be cloned
                }
                if (loadMessage(content, candidate)) {
                    if (isOfCategory(candidate, batch)) {
                        return candidate;
                    }
                    continue; // another compat category's message of the same build
                }
                unusable++; // cut off at the column size, or not a message this producer can clone
                if (unusable >= MAX_UNUSABLE_CANDIDATES) {
                    break;
                }
            }
        } finally {
            content.close();
        }
        throw new IllegalStateException(
                "No usable original test message for build "
                        + batch.buildId
                        + " and category "
                        + batch.category
                        + " on "
                        + platform
                        + " in msg_sended"
                        + (unusable > 0 ? " (" + unusable + " incomplete)" : "")
                        + ", so the rerun cannot reuse its build package and settings.");
    }

    /**
     * The TC pin the consumer of the original message recorded in msg_sended ({@link
     * #TC_PIN_COLUMN}); null when it recorded none (an older run, a message it does not record) or
     * this qaresu has no such column yet.
     */
    private static String recordedTcPin(Connection db, Original original) throws SQLException {
        // looked up first: a statement on a missing column would fail inside this batch's work
        PreparedStatement column =
                db.prepareStatement(
                        "SELECT COUNT(*) FROM db_attribute WHERE class_name = 'msg_sended'"
                                + " AND attr_name = ?");
        try {
            column.setString(1, TC_PIN_COLUMN);
            ResultSet rs = column.executeQuery();
            if (!rs.next() || rs.getInt(1) == 0) {
                return null;
            }
        } finally {
            column.close();
        }
        PreparedStatement ps =
                db.prepareStatement("SELECT " + TC_PIN_COLUMN + " FROM msg_sended WHERE id = ?");
        try {
            ps.setInt(1, original.id);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : null;
        } finally {
            ps.close();
        }
    }

    /**
     * The message keys of a recorded TC pin ({@code TC_PIN_<NAME>:<value>} lines, see {@link
     * #TC_PIN_COLUMN}): none when nothing is recorded. A record the rerun cannot take as the
     * original run's testcases is refused: one whose read of the pin table failed ({@code
     * TC_PIN_ERROR}), or that is not for this message's branch, build or compat server branch, or
     * that lacks a testcase commit or a follow/final/head state. A follow or final row names the
     * build's engine commit; a head record (a build the table has no row for) names none. Reading
     * the table again would test other testcases than the original run did.
     */
    static Properties tcPinKeys(String recorded, Properties original) {
        Properties keys = new Properties();
        if (recorded == null || recorded.trim().length() == 0) {
            return keys;
        }
        for (String line : recorded.split("\r?\n")) {
            line = line.trim();
            if (line.length() == 0) {
                continue;
            }
            java.util.regex.Matcher m = TC_PIN_LINE.matcher(line);
            if (!m.matches()) {
                throw tcPinRefused("has a line that is not TC_PIN_<NAME>:<value>");
            }
            if (keys.containsKey(m.group(1))) {
                throw tcPinRefused("names " + m.group(1) + " twice");
            }
            keys.setProperty(m.group(1), m.group(2));
        }
        String branch = original.getProperty(Constants.MSG_BUILD_SCENARIO_BRANCH_GIT, "").trim();
        if (!branch.equals(keys.getProperty("TC_PIN_BRANCH"))) {
            throw tcPinRefused(
                    "is for branch "
                            + keys.getProperty("TC_PIN_BRANCH")
                            + ", not the message's "
                            + branch);
        }
        if (keys.containsKey("TC_PIN_ERROR")) {
            throw new IllegalStateException(
                    "The original run could not read its TC pin, so the testcases it took are"
                            + " unknown, and a rerun would test others.");
        }
        String state = keys.getProperty("TC_PIN_STATE", "");
        if (!TC_PIN_STATE.matcher(state).matches()) {
            throw tcPinRefused("has no follow, final or head state");
        }
        String buildId = original.getProperty(Constants.MSG_BUILD_ID, "");
        if (state.equals("head")) {
            // a build the pin table has no row for: the consumer took each branch head
            if (keys.containsKey("TC_PIN_ENGINE")) {
                throw tcPinRefused("is a branch head with an engine commit");
            }
        } else {
            String hash = buildId.substring(buildId.lastIndexOf('-') + 1);
            String engine = keys.getProperty("TC_PIN_ENGINE", "");
            if (!TC_SHA.matcher(engine).matches()
                    || hash.length() < 7
                    || !engine.startsWith(hash)) {
                throw tcPinRefused("is not for the engine commit of build " + buildId);
            }
        }
        checkTcCommits(keys, "TC_PIN_CUBRID_TESTCASES");
        // a compat S64 run takes its testcases from the old server's branch; init.sh records that
        // branch's commits only when it is not the build's own branch
        String server = original.getProperty("COMPAT_BUILD_SCENARIO_BRANCH_GIT", "").trim();
        boolean needed =
                server.length() > 0
                        && !server.equals(branch)
                        && original.getProperty("COMPAT_TEST_CATAGORY", "").trim().endsWith("_S64");
        boolean compat = false;
        for (String name : keys.stringPropertyNames()) {
            compat |= name.startsWith(TC_PIN_COMPAT);
        }
        if (needed || compat) {
            if (!server.equals(keys.getProperty(TC_PIN_COMPAT + "BRANCH"))) {
                throw tcPinRefused(
                        "is for server branch "
                                + keys.getProperty(TC_PIN_COMPAT + "BRANCH")
                                + ", not the message's "
                                + server);
            }
            checkTcCommits(keys, TC_PIN_COMPAT + "CUBRID_TESTCASES");
        }
        return keys;
    }

    /** Each testcase commit named with this prefix has 40 digits, and there is at least one. */
    private static void checkTcCommits(Properties keys, String prefix) {
        int commits = 0;
        for (String name : keys.stringPropertyNames()) {
            if (name.startsWith(prefix)) {
                if (!TC_SHA.matcher(keys.getProperty(name)).matches()) {
                    throw tcPinRefused("has no 40-digit commit for " + name);
                }
                commits++;
            }
        }
        if (commits == 0) {
            throw tcPinRefused("has no " + prefix + " commit");
        }
    }

    private static IllegalStateException tcPinRefused(String problem) {
        return new IllegalStateException(
                "The TC pin recorded for the original run "
                        + problem
                        + ", so the rerun cannot take the original run's testcases.");
    }

    /**
     * A queue whose messages can be the original run's: not a rerun queue, not excluded, and
     * serving the run's platform. The same build and category also go to Windows and AIX queues,
     * and a message of another platform would rerun the case with that platform's package and
     * settings, or wait on a queue nobody serves.
     */
    private boolean isCandidateQueue(String queue, String buildType, String platform) {
        if (queue == null || queue.startsWith(queuePrefix)) {
            return false;
        }
        if (!platform.equals(platformOfQueue(queue))) {
            return false;
        }
        return !"coverage".equalsIgnoreCase(buildType) && !isExcludedQueue(queue);
    }

    static boolean isCompatCategory(String category) {
        return category != null
                && (JDBC_COMPAT_CATEGORY.matcher(category).matches()
                        || CCI_COMPAT_CATEGORY.matcher(category).matches());
    }

    /** The msg_sended.build_scenarios values a run of this category can come from. */
    static List<String> messageScenariosOf(String category) {
        if (category != null && JDBC_COMPAT_CATEGORY.matcher(category).matches()) {
            return JDBC_COMPAT_SCENARIOS;
        }
        if (category != null && CCI_COMPAT_CATEGORY.matcher(category).matches()) {
            return CCI_COMPAT_SCENARIOS;
        }
        return java.util.Collections.singletonList(category);
    }

    /**
     * Whether a loaded message is the one of the batch's category: a compat message must name it in
     * COMPAT_TEST_CATAGORY (one message per category, all under the same two scenarios).
     */
    private static boolean isOfCategory(Original candidate, Batch batch) {
        return !isCompatCategory(batch.category)
                || batch.category.equals(
                        candidate.props.getProperty(Constants.MSG_COMPAT_TEST_CATAGORY, "").trim());
    }

    /**
     * windows, aix or linux, from verify_main.env_os (empty: linux, as rerun is only offered for
     * Linux runs).
     */
    static String platformOfOs(String os) {
        String value = os == null ? "" : os.toLowerCase(java.util.Locale.ROOT);
        if (value.startsWith("win")) {
            return "windows";
        }
        return value.startsWith("aix") ? "aix" : "linux";
    }

    /**
     * The platform a queue serves, from its name: QUEUE_CUBRID_QA_SQL_WIN64,
     * QUEUE_CUBRID_QA_SHELL_AIX_64. A name without one is Linux: QUEUE_CUBRID_QA_SHELL_LINUX, and
     * QUEUE_CUBRID_QA_CC_BASIC for isolation.
     */
    static String platformOfQueue(String queue) {
        for (String part : queue.toUpperCase(java.util.Locale.ROOT).split("_")) {
            if (part.startsWith("WIN")) {
                return "windows";
            }
            if (part.startsWith("AIX")) {
                return "aix";
            }
        }
        return "linux";
    }

    /**
     * The run's own message by its msg_id (one indexed row), when it is a usable candidate of this
     * batch; else null.
     */
    private Original messageByMsgId(Connection db, Batch batch, String msgId, String platform)
            throws SQLException {
        Original own = null;
        PreparedStatement ps =
                db.prepareStatement(
                        "SELECT id, msg_id, queue_id, build_type, consume_flag, consume_start_time,"
                                + " build_id, build_scenarios, is_filtered_out, build_generate_msg_way FROM msg_sended WHERE msg_id = ?");
        try {
            ps.setString(1, msgId);
            ResultSet rs = ps.executeQuery();
            while (own == null && rs.next()) {
                // the candidate query's own filter: build_generate_msg_way <> 'RERUN' leaves out
                // NULL as well
                String way = rs.getString(10);
                if (!batch.buildId.equals(rs.getString(7))
                        || !messageScenariosOf(batch.category).contains(rs.getString(8))
                        || !"N".equals(rs.getString(9))
                        || way == null
                        || WAY_RERUN.equals(way)
                        || !isCandidateQueue(rs.getString(3), rs.getString(4), platform)) {
                    continue;
                }
                own = new Original();
                own.id = rs.getInt(1);
                own.msgId = rs.getString(2);
                own.queue = rs.getString(3);
                own.consumed = "FINISHED".equalsIgnoreCase(rs.getString(5));
                own.consumeStart = rs.getTimestamp(6);
            }
            rs.close();
        } finally {
            ps.close();
        }
        if (own == null) {
            return null;
        }
        PreparedStatement content =
                db.prepareStatement("SELECT msg_cont FROM msg_sended WHERE id = ?");
        try {
            return loadMessage(content, own) && isOfCategory(own, batch) ? own : null;
        } finally {
            content.close();
        }
    }

    /**
     * Reads and parses the candidate's message with {@code ps} ({@code SELECT msg_cont FROM
     * msg_sended WHERE id = ?}); false when it was cut off at the column size or lacks a key.
     */
    private static boolean loadMessage(PreparedStatement ps, Original candidate)
            throws SQLException {
        ps.setInt(1, candidate.id);
        ResultSet rs = ps.executeQuery();
        String content = rs.next() ? rs.getString(1) : null;
        rs.close();
        Properties props = parseMessageContent(content);
        if (content == null || content.length() >= MAX_MSG_CONT || !hasRequiredKeys(props)) {
            return false;
        }
        candidate.props = props;
        return true;
    }

    private static boolean hasRequiredKeys(Properties props) {
        for (String key : REQUIRED_KEYS) {
            if (props.getProperty(key, "").trim().length() == 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The message id the run recorded, if any: the sql family keeps it in resultstat.qacomment;
     * shell, isolation, ha_repl and cdc_repl in their main table's msg_id (filled since
     * CUBRIDQA-1740), so a rerun takes that run's own TC pin.
     */
    private String runMessageId(Connection db, Batch batch) {
        String table = batch.srcTb == null ? "" : batch.srcTb.toLowerCase(java.util.Locale.ROOT);
        String sql;
        if (table.equals("resultstat")) {
            sql = "SELECT qacomment FROM resultstat WHERE id = ?";
        } else if (table.equals("shell_main")
                || table.equals("ha_repl_main")
                || table.equals("cdc_repl_main")) {
            sql = "SELECT msg_id FROM " + table + " WHERE main_id = ?";
        } else {
            return null;
        }
        if (batch.srcId <= 0) {
            return null;
        }
        PreparedStatement ps = null;
        try {
            ps = db.prepareStatement(sql);
            ps.setInt(1, batch.srcId);
            ResultSet rs = ps.executeQuery();
            String value = rs.next() ? rs.getString(1) : null;
            rs.close();
            return value != null && MSG_ID.matcher(value.trim()).matches() ? value.trim() : null;
        } catch (SQLException e) {
            log(
                    "could not read the message id of run "
                            + batch.srcTb
                            + "/"
                            + batch.srcId
                            + ": "
                            + e);
            return null;
        } finally {
            close(ps);
        }
    }

    /** When the run ended (verify_main.test_time), or null. */
    private Timestamp runTime(Connection db, Batch batch) {
        PreparedStatement ps = null;
        try {
            ps = db.prepareStatement("SELECT test_time FROM verify_main WHERE id = ?");
            ps.setInt(1, batch.verifyMainId);
            ResultSet rs = ps.executeQuery();
            Timestamp value = rs.next() ? rs.getTimestamp(1) : null;
            rs.close();
            return value;
        } catch (SQLException e) {
            log("could not read the time of run " + batch.verifyMainId + ": " + e);
            return null;
        } finally {
            close(ps);
        }
    }

    private boolean isExcludedQueue(String queue) {
        String upper = queue.toUpperCase();
        for (String part : excludedQueueParts) {
            if (part.length() > 0 && upper.indexOf(part) >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code msg_sended.msg_cont} is {@link Message#toString()}: three header lines, then sorted
     * KEY=VALUE lines.
     */
    static Properties parseMessageContent(String content) {
        Properties props = new Properties();
        if (content == null) {
            return props;
        }
        for (String line : content.split("\r?\n")) {
            if (line.startsWith("Message Content:")
                    || line.startsWith("MSG_ID =")
                    || line.startsWith("MSG_PRIORITY =")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).trim();
            // the clone gets its own id and priority
            if (CLONED_KEY.matcher(key).matches()
                    && !Constants.MSG_MSGID.equals(key)
                    && !"MSG_PRIORITY".equals(key)) {
                props.setProperty(key, line.substring(eq + 1).trim());
            }
        }
        return props;
    }

    /**
     * The package must still be in the build store, or every consumer would fail to install it. The
     * producer node sees the store on disk; elsewhere (a staging producer) the package URL is asked
     * with an HTTP HEAD instead.
     */
    private void checkBuildPackage(Properties props) {
        checkPackage(
                props.getProperty(Constants.MSG_BUILD_URLS, ""),
                Constants.MSG_BUILD_URLS,
                props.getProperty(Constants.MSG_BUILD_ABSOLUTE_PATH),
                props.getProperty(Constants.MSG_BUILD_STORE_ID),
                props.getProperty(Constants.MSG_BUILD_ID));
        if (props.getProperty(Constants.MSG_COMPAT_TEST_CATAGORY) != null) {
            // a compat run installs the other build too (as server or as JDBC driver)
            String url = props.getProperty(Constants.MSG_COMPAT_BUILD_URLS, "");
            String buildId = props.getProperty(Constants.MSG_COMPAT_BUILD_ID, "");
            checkPackage(
                    url, Constants.MSG_COMPAT_BUILD_URLS, null, storeOf(url, buildId), buildId);
        }
    }

    /** The store of a package URL .../<store>/<build>/drop/<file>, or null. */
    static String storeOf(String url, String buildId) {
        int at = buildId.length() == 0 ? -1 : url.indexOf("/" + buildId + "/drop/");
        int from = at <= 0 ? -1 : url.lastIndexOf('/', at - 1);
        return from < 0 ? null : url.substring(from + 1, at);
    }

    private void checkPackage(
            String url, String key, String absolutePath, String store, String buildId) {
        String fileName = url.substring(url.lastIndexOf('/') + 1);
        if (fileName.length() == 0) {
            throw new IllegalStateException("The original message has no " + key + ".");
        }
        List<File> candidates = new ArrayList<File>();
        if (absolutePath != null && absolutePath.length() > 0) {
            candidates.add(new File(absolutePath, fileName));
        }
        String repoRoot = conf.getRepoRoot();
        if (repoRoot != null && repoRoot.trim().length() > 0 && store != null && buildId != null) {
            candidates.add(
                    new File(
                            repoRoot.trim()
                                    + File.separator
                                    + store
                                    + File.separator
                                    + buildId
                                    + File.separator
                                    + "drop",
                            fileName));
        }
        File storeMissing = null;
        for (File candidate : candidates) {
            if (candidate.exists()) {
                return;
            }
            // <store root>/<store>/<build>/drop/<file>: when the store itself is here, the file is
            // really gone
            File storeDir =
                    candidate.getParentFile() == null
                            ? null
                            : candidate.getParentFile().getParentFile();
            storeDir = storeDir == null ? null : storeDir.getParentFile();
            if (storeMissing == null && storeDir != null && storeDir.isDirectory()) {
                storeMissing = candidate;
            }
        }
        if (storeMissing != null) {
            throw new IllegalStateException(
                    "The build package is no longer in the build store: " + storeMissing.getPath());
        }
        int httpStatus = headStatus(url);
        if (httpStatus == 404 || httpStatus == 410) {
            throw new IllegalStateException(
                    "The build package is no longer in the build store: "
                            + url
                            + " (HTTP "
                            + httpStatus
                            + ")");
        }
        if (httpStatus != 200) {
            // unknown (no store here, server error, unreachable): send; a failed install comes back
            // as an error
            log(
                    "cannot confirm "
                            + url
                            + " is in the build store ("
                            + (httpStatus < 0 ? "unreachable" : "HTTP " + httpStatus)
                            + "); sending anyway");
        }
    }

    /** HTTP status of a HEAD request to the package URL, or -1 when it cannot be asked. */
    private static int headStatus(String url) {
        java.net.HttpURLConnection connection = null;
        try {
            connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            connection.setRequestMethod("HEAD");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            return connection.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private javax.jms.Connection openBroker() throws Exception {
        ActiveMQConnectionFactory factory =
                new ActiveMQConnectionFactory(
                        conf.getProperty("activemq_user"),
                        conf.getProperty("activemq_pwd"),
                        boundedBrokerUrl(conf.getProperty("activemq_url")));
        javax.jms.Connection connection = factory.createConnection();
        try {
            connection.start();
        } catch (Exception e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    /**
     * A failover URL retries forever by default, so a broker outage would hang the producer while
     * it holds a claimed batch. Bound it unless the configuration already sets a timeout.
     */
    static String boundedBrokerUrl(String url) {
        String value = url == null ? "" : url.trim();
        if (!value.startsWith("failover:") || value.indexOf("timeout=") >= 0) {
            return value;
        }
        String bounds = "timeout=60000&startupMaxReconnectAttempts=3";
        String rest = value.substring("failover:".length());
        if (rest.startsWith("(")) {
            return value + (rest.indexOf(")?") >= 0 ? "&" : "?") + bounds;
        }
        return "failover:(" + rest + ")?" + bounds;
    }

    private void sendToQueue(javax.jms.Connection broker, Message message) throws Exception {
        Session session = broker.createSession(true, Session.SESSION_TRANSACTED);
        try {
            MessageProducer producer =
                    session.createProducer(session.createQueue(message.getQueue()));
            producer.setDeliveryMode(DeliveryMode.PERSISTENT);
            TextMessage text = session.createTextMessage(message.getText());
            text.setStringProperty(Constants.MSG_MSGID, message.getMsgId());
            Set<?> keys = message.getPropertyKeys();
            for (Object key : keys) {
                text.setStringProperty((String) key, message.getProperty((String) key));
            }
            // expires with QAHome's timeout, so a queue nobody serves does not grow without limit
            producer.send(text, DeliveryMode.PERSISTENT, message.getPriority(), messageTtlMillis);
            session.commit();
        } finally {
            try {
                session.close();
            } catch (Exception e) {
                // The send is decided by now: committed, or failed with the exception already on
                // its way. A
                // broken connection on close must not turn a message waiting in the queue into a
                // batch error.
                log("closing the session of " + message.getMsgId() + " failed: " + e);
            }
        }
    }

    /**
     * Same row SendMessage writes, so ConsumerTimer can track consume_start_time/consume_stop_time.
     */
    private void saveMsgSended(Connection db, Message message, String token) {
        String buildId = message.getProperty(Constants.MSG_BUILD_ID);
        PreparedStatement ps = null;
        try {
            ps =
                    db.prepareStatement(
                            "INSERT INTO msg_sended (msg_id, queue_id, build_version, build_id, build_package_pattern, build_bit,"
                                    + " build_type, build_scenarios, build_generate_msg_way, build_create_time, produce_msg_send_time, consume_flag,"
                                    + " is_filtered_out, full_scenario_id, msg_cont, msg_delay) VALUES (?,?,?,?,?,?,?,?,?,?,NOW(),'NOT START','N',?,?,0)");
            ps.setString(1, message.getMsgId());
            ps.setString(2, message.getQueue());
            ps.setString(3, CommonUtils.getVersion(buildId));
            ps.setString(4, buildId);
            ps.setString(5, message.getProperty(Constants.MSG_BUILD_PACKAGE_PATTERN));
            ps.setInt(6, toInt(message.getProperty(Constants.MSG_BUILD_BIT), 0));
            ps.setString(7, message.getProperty(Constants.MSG_BUILD_TYPE));
            ps.setString(8, message.getProperty(Constants.MSG_BUILD_SCENARIOS));
            ps.setString(9, WAY_RERUN);
            ps.setTimestamp(
                    10,
                    new Timestamp(
                            toLong(
                                    message.getProperty(Constants.MSG_BUILD_CREATE_TIME),
                                    System.currentTimeMillis())));
            ps.setString(11, message.getProperty(Constants.MSG_BUILD_SCENARIOS));
            // the history copy never carries a usable token
            String content = message.toString().replace(token, "<masked>");
            ps.setString(
                    12,
                    content.length() > MAX_MSG_CONT ? content.substring(0, MAX_MSG_CONT) : content);
            ps.executeUpdate();
        } catch (Exception e) {
            // The message is already on the queue; only the consume-time tracking is lost.
            log("could not record " + message.getMsgId() + " in msg_sended: " + e);
        } finally {
            close(ps);
        }
    }

    /**
     * Record where the batch went; SENT unless a fast consumer already started it (RUNNING keeps
     * its status but still gets the queue and message ids). False when the batch was closed
     * meanwhile.
     */
    private boolean markSent(
            Connection db, int batchId, String queue, String msgId, String origMsgId)
            throws SQLException {
        PreparedStatement ps =
                db.prepareStatement(
                        "UPDATE verify_rerun_batch SET status = CASE WHEN status = 'SENDING' THEN 'SENT'"
                                + " ELSE status END, queue_id = ?, msg_id = ?, orig_msg_id = ?, sent_at = SYS_DATETIME"
                                + " WHERE id = ? AND status IN ('SENDING', 'RUNNING')");
        int updated;
        try {
            ps.setString(1, queue);
            ps.setString(2, msgId);
            ps.setString(3, origMsgId);
            ps.setInt(4, batchId);
            updated = ps.executeUpdate();
        } finally {
            ps.close();
        }
        update(
                db,
                "UPDATE verify_rerun SET status = 'SENT' WHERE batch_id = ? AND status = 'REQUESTED'",
                batchId);
        return updated == 1;
    }

    /**
     * Closes a batch this producer still owns (REQUESTED or SENDING; a cancel from QAHome must not
     * be overwritten) with its open cases. The cases close first, under the same condition, so a
     * failure in between leaves a batch that is still open and that a cancel or QAHome's timeout
     * closes, rather than open cases under a closed batch.
     */
    private void fail(Connection db, int batchId, String reason) {
        String message = reason.length() > MAX_ERROR ? reason.substring(0, MAX_ERROR) : reason;
        PreparedStatement ps = null;
        try {
            ps =
                    db.prepareStatement(
                            "UPDATE verify_rerun SET status = 'ERROR', message = ?, finished_at = SYS_DATETIME"
                                    + " WHERE batch_id = ? AND status IN ('REQUESTED', 'SENT', 'RUNNING')"
                                    + " AND EXISTS (SELECT 1 FROM verify_rerun_batch b WHERE b.id = ?"
                                    + " AND b.status IN ('REQUESTED', 'SENDING'))");
            ps.setString(1, message);
            ps.setInt(2, batchId);
            ps.setInt(3, batchId);
            ps.executeUpdate();
            close(ps);
            ps =
                    db.prepareStatement(
                            "UPDATE verify_rerun_batch SET status = 'ERROR', error_message = ?, finished_at = SYS_DATETIME"
                                    + " WHERE id = ? AND status IN ('REQUESTED', 'SENDING')");
            ps.setString(1, message);
            ps.setInt(2, batchId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log("could not mark batch " + batchId + " as failed: " + e);
        } finally {
            close(ps);
        }
    }

    private static int update(Connection db, String sql, int id) throws SQLException {
        PreparedStatement ps = db.prepareStatement(sql);
        try {
            ps.setInt(1, id);
            return ps.executeUpdate();
        } finally {
            ps.close();
        }
    }

    private static void close(PreparedStatement ps) {
        if (ps != null) {
            try {
                ps.close();
            } catch (SQLException e) {
                // ignore
            }
        }
    }

    private static int toInt(String value, int defaultValue) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private static long toLong(String value, long defaultValue) {
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private static void log(String message) {
        System.out.println(
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())
                        + " [RERUN] "
                        + message);
    }

    private static String emptyToNull(String value) {
        return value == null || value.trim().length() == 0 ? null : value.trim();
    }

    static class Batch {
        int id;
        String buildId;
        String category;
        String os;
        int verifyMainId;
        String srcTb;
        int srcId;
        String token;
        String feedbackUrl;
        String logDir;
        int caseCount;
        /**
         * A pull request rerun: refs/pull/<n>/head and the commit QAHome knows on it (null for a
         * normal rerun).
         */
        String tcRef;

        String tcSha;
        /**
         * ONE, ALL, SELECTED, PR or FIX (a fix rerun: the fix's files over the testcases at tcSha).
         */
        String scope;
    }

    static class Original {
        int id;
        String msgId;
        String queue;
        Properties props;
        boolean consumed;
        Timestamp consumeStart;
        /** Which rule picked it, for the log. */
        String how;
        /** The run recorded it as its own message (not a guess among candidates). */
        boolean own;
    }
}
