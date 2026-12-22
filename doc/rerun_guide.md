# Failed-Case Rerun Guide

# 1. Objective
QAHome's per-run fail table has a **Rerun** column. A QA engineer can rerun one failed case, or every
failed case of a run, on the same build with the testcases the original run took. The verdict (pass /
fail / error) is shown next to the case, and a pass verifies the case as `[unknown] Passed on rerun`.
The AI fix page can also rerun the cases of an AI revise / stabilize pull request with the pull request's
testcases, on the newest build of its branch or on the failed build (no auto-verify), and rerun a generated fix
before any pull request exists (its **Rerun Fix** row: the fix's files over the testcases, no auto-verify).

Supported categories (Linux): sql, sql_debug, medium, medium_debug, sql_ext, sql_by_cci, shell,
shell_debug, shell_heavy, shell_long, ha_shell, isolation, isolation_debug, cci, cci_debug, jdbc,
ha_repl, ha_repl_debug, cdc_repl, shell_perf, shell_perf_debug (CUBRIDQA-1768: plain shell suites run by `run_shell`;
the shell runner takes the scenario of the node's template), and the JDBC compat runs (`jdbc_sql_<version>_D`,
`jdbc_sql_<version>_S64`, `jdbc_medium_<version>_D`, `jdbc_medium_<version>_S64`) and the CCI compat runs
(`cci_shell_<version>_D64`, `cci_shell_<version>_S64`; CUBRIDQA-1753). RQG is never rerun, by design: its queries are
random, so a pass on a rerun says nothing about the case. A shell_perf verdict rests on timings, so it holds only on
the same kind of host: the shell_perf template names one test env, the perf host itself, as the daily run uses it.

# 2. How It Works
```
QAHome (rerun.nhn) --request row--> qaresu.verify_rerun_batch
RerunProducer (producer node) --polls--> clones the original run's message (msg_sended)
                              --sends--> RERUN_<original queue>, e.g. RERUN_QUEUE_CUBRID_QA_SHELL_LINUX
start_consumer.sh (every consumer of the original queue)
    polls RERUN_<queue> before <queue> --> common/ext/run_rerun.sh <exec>
        rerun.nhn?m=rerunCases   (case list)
        common/ext/rerun/rerun_<family>.sh   (install build, update testcases, run only those cases)
        upload_to_dailysrv logs  --> <qahome>/qaresult_en/web/test_error/rerun/<batch id>/
        rerun.nhn?m=rerunReport  (one verdict per case), rerun.nhn?m=rerunFinish
```
* The rerun message is a copy of the message that started the original run: same build package,
  build type, `MKEY_CONFIG` and testcase branch. The original is the run's own message when the run
  recorded it (`resultstat.qacomment` for the sql family, `msg_id` of `shell_main` for shell and isolation,
  of `ha_repl_main` and `cdc_repl_main` for ha_repl and cdc_repl; the sql_by_cci harness records none), else the message consumed last before the
  run ended, so a later manual resend is not taken for it; the producer log says when the TC pin comes from
  such a message. It must come from a queue of the run's platform (a queue
  name with `WIN` or `AIX` serves that platform, any other Linux); without one the request is an error. Its `BUILD_GENERATE_MSG_WAY` is `RERUN` and it carries
  `MKEY_RERUN_BATCH_ID`, `MKEY_RERUN_TOKEN`, `MKEY_RERUN_FEEDBACK_URL`, `MKEY_RERUN_LOG_DIR`,
  `MKEY_RERUN_CASE_COUNT`. The producer makes the token when it claims the request; qaresu keeps only
  its SHA-256 and the `msg_sended` copy has it masked. The consumer passes it to QAHome on curl's stdin,
  never on a command line.
* Testcases: the rerun takes the TC commits the original run took (CUBRIDQA-1740). The consumer decides
  them once per message in `init.sh` (`TC_PIN_*`, also passed to the shell / isolation test nodes): a
  store_01 develop build takes its row in the TC pin table, every other message the head of its testcase
  branch at that moment (`TC_PIN_STATE:head`; compat S64 also the head of the server's branch,
  `TC_PIN_COMPAT_*`, which every checkout of that branch takes, also when it has the build's branch name).
  It records them in `msg_sended.tc_pin`, and the producer puts them back into the
  rerun message (CUBRIDQA-1797), so `init.sh` does not decide them again. A record the rerun cannot take as
  the original run's testcases ends the request with an error: a failed read of the pin table
  (`TC_PIN_ERROR`), another branch, build or compat server branch than the message's (a `head` record names no
  engine commit, a pin row the build's), or no 40-digit testcase commit (a compat message also needs its `TC_PIN_COMPAT_*` lines). A
  run without a record (one from before the record, or before the column exists; the producer log says
  `no TC pin recorded`) decides them again at the rerun: a pin row still moves
  while it is the top `follow` row and a branch head moves with every merge, so such a rerun can take TC
  fixes merged after the original run. A develop build the table holds no row for ends with an error after
  10 minutes. The case log names the source (`Testcases from`), and a missing case reads
  `case not found at develop at the build's TC pin (<commit>)` or `… at the message's head`.
* A pull request rerun (`MKEY_RERUN_TC_REF=refs/pull/<n>/head`, `MKEY_RERUN_TC_SHA`) updates the checkout
  as above, then fetches the pull request's head from the testcase repository through a temporary remote made
  the way `run_git_update` makes `auto_update_url` (the checkout's origin with `conf/common.conf`'s
  `git_user` / `git_pwd`, so a fork's branch needs no other access; removed right after, the URL never
  printed) and checks out `MKEY_RERUN_TC_SHA` on the local branch `rerun_tc_pr`; the next `run_git_update`
  moves the checkout back. That commit is the pull request's head when the rerun was requested (QAHome reads it
  on GitHub then): a push after the request does not run, and a head that no longer contains the commit (a
  force push) is refused. The build pin does not apply.
* The rerun of a fix (`MKEY_RERUN_FIX=Y`, `MKEY_RERUN_TC_SHA`, and `MKEY_RERUN_TC_REF` when the fix was made on a
  pull request) first fetches the fix's files from QAHome (`rerun.nhn?m=rerunFiles`, with the batch token): at
  most 20 files, 512 KB each and 2 MB in all, each path plain ASCII, inside the directory of a case of the batch
  and checked against its SHA-256. It updates the checkout as above (the build pin does not apply), checks that
  the checkout's origin is the fix's repository, checks out `MKEY_RERUN_TC_SHA` (the head of the fix's base
  branch, or of the pull request, when the rerun was requested) on the local branch `rerun_fix`, writes the
  files where no symlink leads, and commits them with a fixed author, date and message, so every test env of
  the batch makes the same commit. A fix that changes nothing is an error, and a failure on the way puts the
  checkout back on `MKEY_RERUN_TC_SHA`. The next `run_git_update` moves the checkout back to the branch. The
  case log names the source (`Testcases from: fix files on develop at <commit>`). Every verdict goes to QAHome
  with the SHA-256 of the file lines the consumer fetched (`fixFiles`): QAHome takes a PASS or FAIL of a fix
  only with the digest of what it handed out, so a consumer with an older CTP cannot report the case as it is
  (its ERROR, which says nothing about the fix, is taken). A PASS or FAIL that QAHome refuses is reported
  again as ERROR with QAHome's reason, so the case shows why it has no verdict.
* Test nodes (shell, isolation): before a node updates its testcases, its CTP is upgraded the way a shell run's
  deploy does it: `upgrade.sh` with the consumer's `CTP_BRANCH_NAME` and `CTP_SKIP_UPDATE` (else `1`, which skips).
  No node is upgraded when the consumer has no `CTP_BRANCH_NAME` (`upgrade.sh` would take `master`, a 2021 CTP),
  and a node whose CTP is the consumer's own never is. (An isolation run passes the two values only when the
  consumer sets `CTP_BRANCH_NAME`, and the node's own values apply otherwise.) The batch's
  `setup/git_update_env_<id>.log` says whether the upgrade was done (`[INFO] DONE`, no error), skipped and why,
  stopped before it wrote any file, or not finished cleanly, with its `[ERROR]` and `Exception` lines; in these
  cases the rerun goes on with the node's CTP.
  A node whose upgrade stopped while writing its files (after `begin to expand files`, before `upgrade.sh`'s last
  `DONE`) or could not save a file may have a half-written CTP, so that env is dropped. A cancel stops a running
  upgrade (CUBRIDQA-1798).
* sql family: only the requested cases are staged and run, on a new database. The cases that ran before one in
  the daily run do not run, so a failure caused by what they left (tables, users, parameters) may not reproduce;
  each case log says so. A medium file of an order-dependent directory (`_07_mc_dep`, `_08_mc_ind`:
  `<letter><3 digits>_<name>.sql`, run in name order, each reading what the earlier ones committed) runs after
  the earlier files of its directory, and its case log lists them with their results. That holds for the JDBC
  harness (medium, medium_debug); the CCI harness runs files in directory order, so a medium file it reruns runs
  alone and its case log says so.
* JDBC compat runs (`rerun_compat_jdbc.sh`): a compat message pairs this build with another one
  (`COMPAT_BUILD_*`), and its category (`COMPAT_TEST_CATAGORY`) says which is the server: `_D` runs this build's
  server with the other build's JDBC driver, `_S64` the other build's server with this build's driver. The
  messages are stored under the scenario of their queue, not under the category (the SERVER_64 queue's
  `compat_jdbc_S64` messages carry the `_D` categories, the DRIVER queue's `compat_jdbc_D` the `_S64` ones), so the
  producer looks among both and takes the one naming the run's category; it also checks that the other build's
  package (`COMPAT_BUILD_URLS`) is still in the build store. The runner does what `run_compat_jdbc.sh` does:
  installs the pair (`run_cubrid_install -s` / `-d`) and checks that `cubrid_rel` shows the server build, takes
  the same template (`sql_template_for_<BUILD_SCENARIOS>.conf`, `sql_template.conf` or `MKEY_CONFIG` by the same
  rules), the category's exclude list and patch from `cubrid-testcases/<scenario>/config/
  daily_regression_test_exclude_list_compatibility` on this build's branch and the testcases of this build's
  branch (`_D`), both taken as above (the TC pin of a store_01 develop build, other builds the branch head), or
  the testcases of the server's release branch at the message's head (`_S64`, `COMPAT_BUILD_SCENARIO_BRANCH_GIT`;
  when that is this build's branch, the exclude list and patch take that head too). The patch
  is applied to the checkout as the regular run applies it (the next `run_git_update` resets it; the patch and the
  list are kept in the batch's `setup/` logs), a case of the exclude list is an ERROR with the list's name, and the
  requested cases run as in the sql family with the compat category as `test_category`. A server older than 10.0
  ran the legacy harness (cqt) and is not rerun.
* CCI compat runs (`rerun_compat_cci.sh`): the same pairing with the CCI driver (`_D64` this build's server,
  `_S64` the other build's server), and the same swap of message scenarios (`compat_cci_S64` carries the `_D64`
  categories, `compat_cci_D64` the `_S64` ones). The runner does what `run_compat_cci.sh` does on its node: installs
  the pair there (`run_cubrid_install -s` / `-d`), checks the server build and that `lib/libcascci.so` points at the
  driver copied under `cci/driver`, takes the category's exclude list from `cubrid-testcases-private/interface/CCI/
  shell/config/daily_regression_test_exclude_list_compatibility` on this build's branch and the testcases of
  `interface/CCI/shell/_20_cci` on this build's branch (`_D64`), both taken as above (the TC pin of a store_01
  develop build, other builds the branch head), or the testcases on the server's release branch at the message's
  head (`_S64`; when that is this build's branch, the exclude list takes that head too). The requested cases then run through the shell runner on that host
  (`test_category` = the compat category, `cubrid_download_url` empty since the pair is installed; a template with
  test envs is refused). A case the exclude list names (by the harness's rule: an entry contained in the case's
  path) is an ERROR. A server older than 10.0 and a pull request rerun are refused, as for JDBC.
* Log capture (shell family, for QAHome's AI analysis): each requested case script gets one more command in
  front of its first line in the rerun's checkout (the line count does not change). It sources
  `~/ctp_rerun_work/<batch>/capture.sh` on the test node, which shadows `rm` so that each text file of the
  script's own `cases/` directory that the case or `finish` removes is copied first, then removed by the
  real `rm`, and which copies the text files the case left in that directory when the script exits (2 MB
  per file, 30 MB per case; tunables `RERUN_CAPTURE_FILE_MAX`, `RERUN_CAPTURE_CASE_MAX`). Only files
  directly in `cases/`: not its subdirectories and not `$CUBRID/log`, which whoever needs them looks up on
  the node. Only files the script wrote or changed: one last modified before the script started is an input (a
  checked-out file, or data the case unpacks from its archives, which keeps the archive's dates) and is not
  kept. The scripts are put back after the harness; the copies are published under
  `<rerunId>/capture/` with `INDEX.tsv`. `init.sh` and daily runs are unchanged.
* The logs are uploaded into QAHome's web root, where a `.jsp` would run and a `.html`, `.svg` or a name
  without a known type could open as a page, and cases and testcase repositories choose many of the names. So
  every file is published under a plain name: characters outside `[A-Za-z0-9._@+=,~-]` become `_`, and a
  name not ending in `.log`, `.txt` or `.tsv` gets `.txt` (`x.jsp` -> `x.jsp.txt`, `<base>.master.dump` ->
  `<base>.master.dump.txt`). `INDEX.tsv` gives each capture copy's published name and its original one. A
  file a runner wrote under another name is renamed just before the upload, and the runner log says so.
* A rerun never feeds the normal result paths (no DB feedback, no `*ImportAction.nhn` call, no upload
  to `qa_repository/function`): importing a partial run would hide the original run's fail list.
* A rerun can be cancelled from QAHome (the `in progress` cell opens its details). While the harness
  runs, `run_rerun.sh` asks `rerun.nhn?m=rerunPoll` every `RERUN_POLL_SECONDS` (60); on `CANCEL` it
  kills the runner's process group and the process groups of the steps it runs under `timeout` (TERM, then
  KILL after 30 s), then finishes the runner's own cleanup that the stop cut short (putting the case scripts
  back on the nodes, removing the node dirs), uploads only its runner log (`<batch id>/runner.log`, which
  QAHome's rerun details link) and exits without reporting. CUBRID servers the harness started, and processes already
  started on remote worker nodes, are left to the harness's next cleanup, as after a daily run.
* Killing `run_rerun.sh` itself (TERM, INT or HUP) closes the request in QAHome with its unreported cases
  as `error`; while the harness runs, it first stops the harness and finishes its cleanup the same way, and
  uploads its runner log after. Further TERM / INT / HUP signals are ignored until it is done.
* A consumer takes at most one rerun message of a queue before that queue's regular poll, so a
  rerun waits only for the run already in progress on the node. An interrupted rerun is not resumed
  (no continue mode). A request that stays in one stage longer than QAHome's `rerun.timeout.hours` (24) - not
  sent (from the request), not taken from the queue (from the send, when its message expires from the queue),
  or running (from the start) - becomes `error`, `timed out: <stage>`; a consumer that takes it anyway is
  refused, and a running one is told to stop on its next `rerunPoll`.
* Calls to QAHome are retried with a backoff (about 5 minutes in all) when it cannot be reached, so a
  QAHome restart does not lose a rerun. `${CTP_HOME}/result/rerun/` keeps the newest 20 batches
  (`RERUN_KEEP_BATCHES`); the raw harness logs and conf copies of a batch are removed once it is reported.

# 3. Deploy
## 3.1 Producer node
The producer node (the one that runs `start_producer.sh` / `sender.sh`) needs nothing new beyond its
existing `conf/common.conf` / `conf/producer.conf` (`qahome_db_*`, `activemq_*`,
`build.repository.root`). Optional keys, in `conf/rerun.conf` or `conf/producer.conf`:

| key | default | meaning |
|---|---|---|
| `rerun.poll.interval.seconds` | `60` | how often requests are read |
| `rerun.queue.prefix` | `RERUN_` | rerun queue = prefix + original queue |
| `rerun.batch.limit` | `20` | requests handled per pass |
| `rerun.queue.exclude` | `MEMORY_LEAK,CODE_COVERAGE` | queues never used as the original run (they reuse category names) |
| `rerun.message.ttl.hours` | `24` | a rerun message nobody took leaves the queue; keep it at QAHome's `rerun.timeout.hours` |

A `failover:` broker URL is given a 60 s send timeout and 3 startup reconnect attempts unless it sets a
`timeout` itself, and the producer connects before it claims any request, so a broker outage leaves the
requests waiting instead of half sent.

Start it in the background (PID in `conf/rerun_producer_PID`; a second start is refused) and stop it:
```
$ cd ~/CTP/common/script
$ nohup sh start_rerun_producer.sh > ~/rerun_producer.log 2>&1 &
$ sh start_rerun_producer.sh --stop
```
The scheduler jar must contain `RerunProducer`: after the merge, wait for the CI commit that deploys the
new build artifacts.
Off the producer node (e.g. a staging producer), the build-store check falls back to an HTTP HEAD
request on `BUILD_URLS`.

Check what it would send without changing anything:
```
$ sh start_rerun_producer.sh --dry-run --once
```

## 3.2 Consumers
Nothing to configure: `start_consumer.sh` polls `RERUN_<queue>` for every queue it serves that the producer can
send reruns for: a queue whose exec is `run_sql`, `run_sql_by_cci`, `run_shell`, `run_jdbc`, `run_isolation`,
`run_ha_repl`, `run_cdc_repl`, `run_compat_jdbc` or `run_compat_cci`, and not a memory-leak, coverage, Windows or AIX queue. Other queues are not
polled, and no `RERUN_` queue is made for them on the broker. To keep a
node out of reruns, start it with `--without-rerun`:
```
$ nohup sh start_consumer.sh -q QUEUE_CUBRID_QA_SHELL_LINUX -exec run_shell --without-rerun &
```
A node can also serve reruns only — it never takes a regular message nor resumes a regular run — and
use another queue prefix, which is how a staging test borrows a node without touching daily QA:
```
$ nohup sh start_consumer.sh -q QUEUE_CUBRID_QA_SHELL_LINUX -exec run_shell --rerun-only --rerun-prefix RERUNTEST_ --without-sync &
```
The prefix must end with `_` (an empty one would make the rerun queue the regular queue), and
`--rerun-only` cannot be combined with `--without-rerun` or `--debug`; the consumer refuses to start
otherwise. A message on a rerun queue that is not `BUILD_GENERATE_MSG_WAY=RERUN` is ignored.
The consumer must be able to reach QAHome's `rerun.nhn` over HTTP (`MKEY_RERUN_FEEDBACK_URL`, set by
QAHome's `rerun.feedback.url`). That URL must be a plain `http(s)://` URL (letters, digits and `. _ : / -`) and
`rerun.log.upload.dir` a plain path (`. _ / -`, no `..`): a consumer drops any other message, so the producer
fails such a request at once instead.

# 4. Check a Rerun
* Queue: the `RERUN_*` queues in the ActiveMQ console.
* Consumer: `nohup.out` shows `Action: RERUN_<queue>, run_rerun.sh <exec>, RERUN`, and
  `${CTP_HOME}/result/rerun/batch_<id>/` holds the case list, verdicts and logs.
* QAHome: `verify_rerun_batch` / `verify_rerun` in qaresu; the Rerun column of the run's fail table.
