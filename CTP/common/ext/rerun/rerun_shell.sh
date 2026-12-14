#!/bin/bash
# 
# Copyright (c) 2016, Search Solution Corporation. All rights reserved.
# 
# Redistribution and use in source and binary forms, with or without 
# modification, are permitted provided that the following conditions are met:
# 
#   * Redistributions of source code must retain the above copyright notice, 
#     this list of conditions and the following disclaimer.
# 
#   * Redistributions in binary form must reproduce the above copyright 
#     notice, this list of conditions and the following disclaimer in 
#     the documentation and/or other materials provided with the distribution.
# 
#   * Neither the name of the copyright holder nor the names of its contributors may be used to endorse or promote products 
#     derived from this software without specific prior written permission.
# 
# THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, 
# INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE 
# DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, 
# SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR 
# SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
# WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE 
# USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE. 
#
# Rerun runner of the CTP shell harness: shell, shell_debug, shell_heavy, shell_long, ha_shell, cci, cci_debug
# (CUBRIDQA-1632), and shell_perf, shell_perf_debug (CUBRIDQA-1768).
#
# How the subset runs (research note rerun-shell-family.md):
#   1. the template is the one run_shell.sh uses (shell_template_for_<cat>.conf, else shell_template.conf); it is
#      copied into RERUN_WORK - conf/shell_runtime.conf is never written nor reused, and there is no fallback to
#      conf/shell.conf (wrong repo). Cubrid parameters the server build does not know are dropped from the copy
#      (common/script/strip_unsupported_conf_params; the server build is RERUN_SHELL_SERVER_BUILD_ID, set by
#      rerun_compat_cci, else BUILD_ID). The build is deployed by the harness from cubrid_download_url=$url with the
#      template's cubrid_install_role, as in run_shell.sh (a coverage role is refused);
#   2. up to RERUN_MAX_ENVS reachable test envs are kept, in template order (main host and ssh.relatedhosts
#      checked over ssh first: one dead env makes the harness QUIT); the others' env.<id>.* keys are pruned. A
#      template without env.* runs locally (cci), as the daily run does;
#   3. on each kept env (cases are discovered and run there, not on the consumer) the scenario checkout is
#      updated with run_git_update under a timeout, the branch is verified and the commit read; every further
#      env is pinned to the first env's commit (git reset --hard), so the batch runs one commit;
#   4. cases run in place (they source ../../common files and init_path helpers): one harness run with the
#      template's scenario and testcase_exclude_from_file = the highest directories (else cases) that hold no
#      requested case (same find as Dispatch, run on the env; no entry matches inside a requested path), written to
#      $HOME/ctp_rerun_work/<batch>/exclude.txt on every kept env. testcase_update_yn=false (already updated),
#      testcase_workspace_dir removed (it would copy the cases elsewhere), feedback_type=file, no notice URL, no
#      feedback DB keys, testcase_retry_num=0, test_continue_yn=false, delete_testcase_after_each_execution_yn=false;
#   4b. each requested case script sources $W/capture.sh from its first line (log capture for the AI analysis,
#      rerun_common.sh): copies of the text files it writes in its cases/ directory (those it removes, and those
#      it left at exit; inputs older than the script are skipped) come back under <rerunId>/capture/; the scripts
#      are put back right after the harness;
#   5. verdict per case from the JUnit XML in result/shell/current_runtime_logs (rerun_junit_xml) (<testcase file=...>: no child =
#      PASS, <failure> = FAIL, <skipped> = ERROR "skipped at HEAD", <error> = ERROR); when the XML has no element
#      (harness killed before it closed the file) the console line "[TESTCASE] <file> EnvId=<id> [OK|NOK]" is used;
#      neither = ERROR. The case log holds the XML element (result items, console output), the worker-log section
#      and the feedback.log entry.
#
# Known limits:
#   - a case runs on a freshly deployed env without the cases that ran before it on that env in the daily run;
#   - the env differs from the original one (verify_item does not record it); cases use the template's
#     testcase_timeout_in_secs (shell_long has none: hours per case) and testcase_exclude_by_macro;
#   - the harness rewrites result/shell/current_runtime_logs (the daily run's live logs) like any shell run;
#   - each run discovers the whole scenario tree, so feedback.log / harness log list thousands of
#     [SKIP_BY_BUG] / "Skipped File(Temp)" entries; they are filtered out of the published copies.

function rerun_shell() {
    rerun_init shell
    rerun_precheck_message || return 0
    rerun_shell_run
}

# rerun_shell_run: the run once rerun_init and the message check passed. rerun_compat_cci reuses it with hooks that
# are unset for the shell family: RERUN_CATEGORY (test_category and the JUnit XML name), RERUN_SHELL_SCENARIO (the
# scenario the regular run forces), RERUN_SHELL_EXCLUDED (an exclude list, Dispatch's rule: a case whose path
# plus "/" contains an entry; such a case is an ERROR) and RERUN_SHELL_LOCAL_INSTALL=Y (the build was installed
# on this host; cubrid_download_url stays empty, and a template with test envs is refused).
function rerun_shell_run() {
    local template conf scen_raw map req ncase max envs id c kept="" first_rel="" first_total="" out f
    local sce under base name log xml vfile raw files key st note fattr blk extra last_err="" cat dl

    cat=${RERUN_CATEGORY:-$BUILD_SCENARIOS}
    if [ -f "${CTP_HOME}/conf/shell_template_for_${BUILD_SCENARIOS}.conf" ]; then
        template=${CTP_HOME}/conf/shell_template_for_${BUILD_SCENARIOS}.conf
    elif [ -f "${CTP_HOME}/conf/shell_template.conf" ]; then
        template=${CTP_HOME}/conf/shell_template.conf
    else
        rerun_error_all "no conf/shell_template_for_${BUILD_SCENARIOS}.conf nor conf/shell_template.conf on ${USER}@$(hostname)"
        return 0
    fi
    conf=$RERUN_FAM_WORK/shell_rerun.conf
    cp -f "$template" "$conf"
    bash "${CTP_HOME}/common/script/strip_unsupported_conf_params" "$conf" "${RERUN_SHELL_SERVER_BUILD_ID:-$BUILD_ID}"
    rerun_on_exit "rm -f '$conf'"
    rerun_secrets_from_conf "$conf"
    if ! rerun_conf_role_guard "$conf"; then
        rerun_error_all "$RERUN_LAST_ERROR"
        return 0
    fi
    if [ -n "$RERUN_SHELL_SCENARIO" ]; then
        rerun_conf_drop_keys "$conf" scenario
        ini.sh "$conf" scenario "$RERUN_SHELL_SCENARIO"
    fi
    if [ "$RERUN_SHELL_LOCAL_INSTALL" == "Y" ] && [ -n "$(rerun_env_ids "$conf")" ]; then
        rerun_error_all "the template ${template##*/} names test envs, but this run installs its builds on ${USER}@$(hostname) only"
        return 0
    fi
    scen_raw=$(rerun_conf_get "$conf" scenario)
    if [ -z "$scen_raw" ]; then
        rerun_error_all "the template ${template##*/} has no scenario"
        return 0
    fi
    if ! rerun_split_scenario "$scen_raw"; then
        rerun_error_all "$RERUN_LAST_ERROR"
        return 0
    fi

    # sce_id -> path under the scenario; the harness case shape is <name>/cases/<name>.sh
    map=$RERUN_FAM_WORK/cases.map
    req=$RERUN_FAM_WORK/requested.txt
    : > "$map"
    while IFS=$'\t' read -r id sce <&3; do
        sce=${sce%$'\r'}
        if [ -n "$RERUN_SCEN_REL" ]; then
            under=${sce#"$RERUN_SCEN_REL"/}
        else
            under=$sce
        fi
        base=$(basename "$sce")
        name=$(basename "$(dirname "$(dirname "$sce")")")
        if rerun_bad_path "$sce" || [ "$under" == "$sce" -a -n "$RERUN_SCEN_REL" ] || [[ "$sce" != */cases/*.sh ]] ||
            [ "$(basename "$(dirname "$sce")")" != "cases" ] || [ "$name.sh" != "$base" ]; then
            rerun_verdict "$id" ERROR "" "'${sce}' is not a ${cat} case of ${RERUN_REPO_NAME}/${RERUN_SCEN_REL} (<name>/cases/<name>.sh)"
            continue
        fi
        if rerun_shell_excluded "$sce"; then
            rerun_verdict "$id" ERROR "" "the case is excluded from ${cat} runs (${RERUN_SHELL_EXCLUDED_BY} in ${RERUN_SHELL_EXCLUDED_NAME})"
            continue
        fi
        printf '%s\t%s\t%s\n' "$id" "$sce" "$under" >> "$map"
    done 3< "$RERUN_CASES_FILE"
    if [ ! -s "$map" ]; then
        return 0
    fi
    cut -f3 "$map" | sort -u > "$req"
    ncase=$(wc -l < "$req")

    # test envs
    max=$RERUN_MAX_ENVS
    [ "$ncase" -lt "$max" ] && max=$ncase
    envs=$(rerun_pick_envs "$conf" shell "$max")
    if [ -z "$envs" ]; then
        rerun_error_all "no reachable test env in ${template##*/} (envs: $(rerun_env_ids "$conf" | tr '\n' ' '))"
        return 0
    fi
    rerun_log "test env(s): $(echo $envs)"

    # update, pin, and build the complement exclude list on every env
    for id in $envs; do
        rerun_on_exit "$(rerun_env_cleanup_cmd "$conf" "$id")"
        if ! rerun_env_git_update "$conf" "$id" "$scen_raw" "$RERUN_TC_COMMIT"; then
            last_err=$RERUN_LAST_ERROR
            rerun_log "env ${id} dropped: ${RERUN_LAST_ERROR}"
            continue
        fi
        c=$RERUN_GIT_COMMIT
        [ -z "$RERUN_TC_COMMIT" ] && rerun_set_tc_commit "$c"
        if ! rerun_env_push_file "$conf" "$id" "$req" requested.txt; then
            last_err="cannot copy the case list to env ${id}"
            rerun_log "env ${id} dropped: ${last_err}"
            continue
        fi
        f=$(rerun_script prepare)
        echo "d=$scen_raw" >> "$f"
        cat >> "$f" <<'EOF'
home=$(cd "$HOME"; pwd)
sd=$(cd "$d" 2>/dev/null && pwd)
if [ -z "$sd" ]; then echo "RERUN_ERROR=scenario $d not found"; exit 0; fi
case "$sd" in
    "$home") rel=. ;;
    "$home"/*) rel=${sd#"$home"/} ;;
    *) rel=$sd ;;
esac
echo "RERUN_REL=$rel"
cd
find "$rel" -name "*.sh" -type f -print | xargs -i echo {} | awk -F "/" '{ if( $(NF-2)".sh"== $NF) print }' > "$W/all.txt"
awk -v rel="$rel" 'NF > 0 { print rel "/" $0 }' "$W/requested.txt" > "$W/requested_full.txt"
# Exclude the highest directory that holds no requested case, else the case itself: Dispatch matches each entry
# against every case left, so one line per unrequested case would cost about N*N/2 matches on a large tree. It
# matches an entry anywhere in a path, so an entry found inside a requested case's path is split further.
awk '
    FILENAME == ARGV[1] {
        if ($0 == "") next
        req[++nr] = $0 "/"; want[$0] = 1
        n = split($0, p, "/"); d = p[1]; keep[d] = 1
        for (i = 2; i < n; i++) { d = d "/" p[i]; keep[d] = 1 }
        next
    }
    $0 != "" && !($0 in want) { all[++na] = $0 }
    END {
        do {
            changed = 0; ne = 0; split("", seen)
            for (k = 1; k <= na; k++) {
                n = split(all[k], p, "/"); d = p[1]; e = all[k] "/"
                if (!(d in keep)) e = d "/"
                else for (i = 2; i < n; i++) { d = d "/" p[i]; if (!(d in keep)) { e = d "/"; break } }
                if (!(e in seen)) { seen[e] = 1; ent[++ne] = e }
            }
            for (j = 1; j <= ne; j++) for (r = 1; r <= nr; r++) {
                if (index(req[r], ent[j]) == 0) continue
                d = substr(ent[j], 1, length(ent[j]) - 1)
                if (!(d in keep)) { keep[d] = 1; changed = 1 }
            }
        } while (changed)
        for (j = 1; j <= ne; j++) print ent[j]
    }' "$W/requested_full.txt" "$W/all.txt" > "$W/exclude.txt"
awk -v rel="$rel" 'FILENAME == ARGV[1] { have[$0] = 1; next } { print (($0 in have) ? "RERUN_FOUND " : "RERUN_MISSING ") substr($0, length(rel) + 2) }' "$W/all.txt" "$W/requested_full.txt"
echo "RERUN_TOTAL=$(wc -l < "$W/all.txt")"
echo "RERUN_EXCLUDED=$(wc -l < "$W/exclude.txt")"
EOF
        out=$(rerun_env_exec "$conf" "$id" "" "$RERUN_REMOTE_TIMEOUT" "$f")
        echo "$out" > "$RERUN_FAM_WORK/prepare_env_$id.log"
        rerun_save_log "$RERUN_FAM_WORK/prepare_env_$id.log" "setup/prepare_env_$id.log"
        if echo "$out" | grep -q '^RERUN_ERROR=' || ! echo "$out" | grep -q '^RERUN_TOTAL='; then
            last_err="case discovery failed on env ${id}: $(echo "$out" | grep -m1 -E '^RERUN_ERROR=|^ERROR' | cut -c1-200)"
            rerun_log "env ${id} dropped: ${last_err}"
            continue
        fi
        if [ -z "$first_total" ]; then
            first_total=$(echo "$out" | sed -n 's/^RERUN_TOTAL=//p')
            first_rel=$(echo "$out" | sed -n 's/^RERUN_REL=//p')
            echo "$out" | sed -n 's/^RERUN_FOUND //p' > "$RERUN_FAM_WORK/found.txt"
            echo "$out" | sed -n 's/^RERUN_MISSING //p' > "$RERUN_FAM_WORK/missing.txt"
        elif [ "$(echo "$out" | sed -n 's/^RERUN_TOTAL=//p')" != "$first_total" ]; then
            last_err="env ${id} sees a different case tree than the first env"
            rerun_log "env ${id} dropped: ${last_err}"
            continue
        fi
        kept="$kept $id"
    done
    if [ -z "$kept" ]; then
        rerun_error_all "${last_err:-no usable test env}"
        return 0
    fi
    rerun_log "env(s) kept:${kept}; ${first_total} case(s) under ${first_rel}, testcase commit ${RERUN_TC_COMMIT}"

    # requested cases missing from the testcases taken
    awk -F'\t' 'FILENAME == ARGV[1] { miss[$0] = 1; next } ($3 in miss) { print $1 }' "$RERUN_FAM_WORK/missing.txt" "$map" > "$RERUN_FAM_WORK/missing_ids.txt"
    while IFS= read -r id <&3; do
        rerun_verdict "$id" ERROR "" "case not found at $(rerun_tc_where) (${RERUN_TC_COMMIT:0:10})"
    done 3< "$RERUN_FAM_WORK/missing_ids.txt"
    if [ ! -s "$RERUN_FAM_WORK/found.txt" ]; then
        rerun_log "no requested case exists in the testcases taken; the harness is not started"
        return 0
    fi

    # rerun conf (as run_shell.sh, plus the rerun overrides)
    if [ "$(echo $kept)" != "local" ]; then
        rerun_conf_keep_envs "$conf" $kept
    fi
    rerun_conf_drop_keys "$conf" testcase_update_yn testcase_exclude_from_file testcase_workspace_dir \
        delete_testcase_after_each_execution_yn test_category testcase_git_branch cubrid_download_url
    ini.sh "$conf" testcase_update_yn false
    ini.sh "$conf" testcase_exclude_from_file '${HOME}'/${RERUN_NODE_DIR}/${RERUN_TAG}/exclude.txt
    ini.sh "$conf" delete_testcase_after_each_execution_yn false
    ini.sh "$conf" test_category "$cat"
    ini.sh "$conf" testcase_git_branch "$RERUN_BRANCH"
    dl=$url
    [ "$RERUN_SHELL_LOCAL_INSTALL" == "Y" ] && dl=""
    ini.sh "$conf" cubrid_download_url "$dl"
    if ! rerun_conf_silence "$conf" || ! rerun_conf_assert "$conf" testcase_update_yn false ||
        ! rerun_conf_assert "$conf" testcase_exclude_from_file "\${HOME}/${RERUN_NODE_DIR}/${RERUN_TAG}/exclude.txt" ||
        ! rerun_conf_assert "$conf" testcase_workspace_dir "" || ! rerun_conf_assert "$conf" scenario "$scen_raw" ||
        ! rerun_conf_assert "$conf" cubrid_download_url "$dl"; then
        rerun_error_all "$RERUN_LAST_ERROR"
        return 0
    fi

    # log capture for the AI analysis (rerun_common.sh): the requested case scripts source $W/capture.sh
    for id in $kept; do
        rerun_capture_install "$conf" "$id"
    done

    # run once for the batch
    # as run_shell.sh; a local install (the compat run) has run its own action before installing
    if [ -f "${CTP_HOME}/conf/shell.act" ] && [ "$RERUN_SHELL_LOCAL_INSTALL" != "Y" ]; then
        rerun_run_action shell.act
    fi
    rerun_clean_runtime_logs shell
    log=$RERUN_FAM_WORK/harness.log
    rerun_run_harness shell "$conf" "$log" "${RERUN_HARNESS_TIMEOUT:-72000}"
    rerun_save_log "$log" harness/harness.log 'Skipped File[(]Temp[)]: '
    rerun_save_runtime_logs shell '^[[]SKIP_BY_BUG[]] '
    for id in $kept; do
        rerun_capture_collect "$conf" "$id"
    done

    # verdicts: the JUnit XML first, the console line as fallback
    xml=$(rerun_junit_xml "${CTP_HOME}/result/shell/current_runtime_logs")
    raw=$RERUN_FAM_WORK/verdicts_raw.tsv
    vfile=$RERUN_FAM_WORK/verdicts.tsv
    files=$RERUN_FAM_WORK/files.tsv
    grep '^\[TESTCASE\] ' "$log" > "$RERUN_FAM_WORK/console_verdicts.txt"
    rerun_junit_verdicts "$xml" > "$RERUN_FAM_WORK/junit.tsv"
    awk -F'\t' -v under_of="$first_rel/" -v repo_scen="${RERUN_REPO_NAME}/${RERUN_SCEN_REL:+$RERUN_SCEN_REL/}" -v xmlname="${xml##*/}" '
        # case path as discovered on env[0] -> path under the scenario (the case map key)
        function keyof(f,   p) {
            if (index(f, under_of) == 1) return substr(f, length(under_of) + 1)
            p = index(f, repo_scen); return (p > 0) ? substr(f, p + length(repo_scen)) : ""
        }
        FILENAME == ARGV[1] {
            split($0, w, " "); k = keyof(w[2]); if (k == "") next
            env[k] = ""; if (match($0, /EnvId=[^ ]+/)) env[k] = substr($0, RSTART, RLENGTH)
            cst[k] = (index($0, "[NOK]") > 0) ? "FAIL" : ((index($0, "[OK]") > 0) ? "PASS" : "ERROR"); cf[k] = w[2]
            next
        }
        {
            k = keyof($1); if (k == "") next
            jst[k] = $2; jf[k] = $1
        }
        END {
            for (k in cst) if (!(k in jst)) print k "\t" cst[k] "\tverdict from the harness console (" xmlname " has none)" (env[k] == "" ? "" : "; " env[k]) "\t" cf[k]
            for (k in jst) {
                st = jst[k]; note = (k in env) ? env[k] : ""
                if (st == "SKIP") { st = "ERROR"; note = "skipped by the harness (testcase_exclude_by_macro)" }
                else if (st == "ERROR") note = "the harness reported an unknown status"
                print k "\t" st "\t" note "\t" jf[k]
            }
        }' "$RERUN_FAM_WORK/console_verdicts.txt" "$RERUN_FAM_WORK/junit.tsv" > "$raw"
    cut -f1-3 "$raw" > "$vfile"
    cut -f1,4 "$raw" > "$files"
    while IFS=$'\t' read -r key st note fattr <&3; do
        [ "$st" == "FAIL" ] || continue
        blk=$(rerun_junit_block "$xml" "$fattr")
        extra=""
        echo "$blk" | grep -q 'NOK timeout' && extra="timeout"
        echo "$blk" | grep -qE 'NOK found core file|NOK found fatal error' && extra="${extra:+$extra, }core file or fatal error found"
        if [ -n "$extra" ]; then
            printf '%s\tFAIL\t%s\n' "$key" "${extra}${note:+; $note}" >> "$vfile"
        fi
    done 3< "$raw"

    RERUN_SHELL_XML=$xml
    RERUN_SHELL_FILES=$files
    RERUN_SHELL_REL=$first_rel
    rerun_report_cases "$map" "$vfile" rerun_shell_case_log "no verdict: neither ${xml##*/} nor the harness console has this case"
}

# rerun_shell_excluded <sce>: whether RERUN_SHELL_EXCLUDED holds an entry the case's path plus "/" contains (the
# harness's Dispatch rule: entries are trimmed, empty, "#" and "--" lines skipped, and each gets a trailing "/", so
# it matches whole path parts); sets RERUN_SHELL_EXCLUDED_BY.
function rerun_shell_excluded() {
    local e m
    RERUN_SHELL_EXCLUDED_BY=""
    [ -n "$RERUN_SHELL_EXCLUDED" ] && [ -s "$RERUN_SHELL_EXCLUDED" ] || return 1
    while IFS= read -r e; do
        e=$(echo "$e" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//')
        case "$e" in "" | \#* | --*) continue ;; esac
        m=$e
        [[ "$m" == */ ]] || m="$m/"
        if [[ "$1/" == *"$m"* ]]; then
            RERUN_SHELL_EXCLUDED_BY=$e
            return 0
        fi
    done < "$RERUN_SHELL_EXCLUDED"
    return 1
}

# rerun_shell_case_log <rerunId> <sce> <key> <status> <note>
function rerun_shell_case_log() {
    local key=$3 fattr t d=${CTP_HOME}/result/shell/current_runtime_logs
    fattr=$(awk -F'\t' -v k="$key" '$1 == k { f = $2 } END { print f }' "$RERUN_SHELL_FILES")
    [ -z "$fattr" ] && fattr=$RERUN_SHELL_REL/$key
    # rerun_compat_cci: how the pair ran (unset for the shell family)
    [ -n "$RERUN_SHELL_HOW_NOTE" ] && echo "$RERUN_SHELL_HOW_NOTE" | rerun_case_log_section "how the case ran"
    rerun_junit_block "$RERUN_SHELL_XML" "$fattr" | rerun_case_log_section "${RERUN_SHELL_XML##*/} (result items; console output on failure)"
    for t in "$d"/test_*.log; do
        [ -f "$t" ] || continue
        grep -qF "[TESTCASE] $fattr" "$t" || continue
        rerun_extract_block "$t" "[TESTCASE] $fattr" '^[[]TESTCASE[]] ' | rerun_case_log_section "worker log ${t##*/}"
    done
    rerun_extract_block "$d/feedback.log" " $fattr " '^[[](OK|NOK|SKIP_BY_MACRO|SKIP_BY_BUG|UNKNOWN)[]]|^[[]TEST STOP[]]|^=============' |
        rerun_case_log_section "feedback.log"
    t=$(rerun_capture_publish "$1" "$RERUN_SHELL_REL/$(dirname "$key")")
    [ -n "$t" ] && echo "$t" | rerun_case_log_section "captured files of the cases directory (copied before the case removed them, and at its exit)"
}
