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

SVR_SITE="china"
result="${CTP_HOME}/common/sched/result/consumerMsg.info"
statusFile="${CTP_HOME}/common/sched/status/STATUS.TXT"

function analyzeMessageInfo() {
	SVR_SITE=$1
	`cat $result |grep ":" |grep -v "Max Version of" | sed "s/:/=/" | sed "s/^/export /"`
	 if [ "$BUILD_SVN_BRANCH_NEW" ]
	 then 
		BUILD_SVN_BRANCH=$BUILD_SVN_BRANCH_NEW
		export BUILD_SVN_BRANCH
	 fi
 
    if [ "$SVR_SITE" == 'china' ]
    then
        url=$BUILD_URLS
	    com_url=$COMPAT_BUILD_URLS
	    com_img_url=$DBIMG_BUILD_URLS
	    src_url=$BUILD_URLS_1
    else
	    if [ "$BUILD_TYPE" == "coverage" ];then
	   	    url=$BUILD_URLS_KR_REPO1
		    src_url=$BUILD_URLS_KR_REPO1_1	
	    else
           	url=$BUILD_URLS_KR
           	com_url=$COMPAT_BUILD_URLS_KR
           	com_img_url=$DBIMG_BUILD_URLS_KR
	    	src_url=$BUILD_URLS_KR_1
	    fi
    fi

    export url com_url com_img_url src_url
    fn=${url##*/}
    fexe=${fn##*.}
    if [ "$fexe" == 'zip' ]
    then
        isWin='yes'
    fi
	
	if [ -f $statusFile ]		
 	then		
 		echo "TEST_TYPE:$BUILD_SCENARIOS" >> $statusFile		
 		echo "TEST_BUILD:$BUILD_ID" >> $statusFile		
 	fi 
}

# Every TC checkout of the run, here and on the workers (run_git_update), takes the commits of this
# one read, so a branch or a follow row that moves during the run cannot give two workers different TC.
function exportTcPin() {
    local pin
    # SVN builds and some performance queues name no test case branch
    [ -n "$BUILD_SCENARIO_BRANCH_GIT" ] || return 0
    export TC_PIN_BRANCH=$BUILD_SCENARIO_BRANCH_GIT
    # BUILD_SCENARIO_BRANCH_GIT comes from the sender's conf by minor version, not from the engine branch.
    # The regular producer sends develop builds from store_01; store_99 holds the feature/* builds, which
    # name no engine branch to find a row by, and generate_build_test.sh sends them as AUTO too.
    # sender.sh (MANUAL) takes the branch head unless TC_SOURCE=pin.
    if [ "$BUILD_STORE_ID" == "store_01" ] && [ "$BUILD_SCENARIO_BRANCH_GIT" == "develop" ] \
        && { [ "$BUILD_GENERATE_MSG_WAY" != "MANUAL" ] || [ "$TC_SOURCE" == "pin" ]; }; then
        pin=`${CTP_HOME}/common/script/read_tc_pin -b "$TC_PIN_BRANCH" -e "${BUILD_ID##*-}"`
    else
        pin=`${CTP_HOME}/common/script/read_tc_head -b "$TC_PIN_BRANCH"`
    fi || {
        # run_git_update stops on this value, so tests that take no TC still run
        export TC_PIN_ERROR=1
        return 0
    }
    echo "TC commits of BUILD_ID=$BUILD_ID on $TC_PIN_BRANCH:"
    echo "$pin"
    exportTcPinLines "" "$pin"
    # compat S64 takes its test cases from the head of the other build's server branch (run_compat_jdbc.sh,
    # run_compat_cci.sh), also when that branch has the build's name; a QAHome rerun needs these lines then too
    [ -n "$COMPAT_BUILD_SCENARIO_BRANCH_GIT" ] || return 0
    export TC_PIN_COMPAT_BRANCH=$COMPAT_BUILD_SCENARIO_BRANCH_GIT
    if ! pin=`${CTP_HOME}/common/script/read_tc_head -b "$TC_PIN_COMPAT_BRANCH"`; then
        export TC_PIN_ERROR=1
        return 0
    fi
    echo "TC commits of the compat server on $TC_PIN_COMPAT_BRANCH:"
    echo "$pin"
    exportTcPinLines COMPAT_ "`grep -v '^state ' <<<"$pin"`"
}

# exportTcPinLines <prefix> <"name value" lines>: exports TC_PIN_<prefix><NAME>=<value>
function exportTcPinLines() {
    local name value
    while read -r name value; do
        name=`echo "$1$name" | tr 'a-z-' 'A-Z_'`
        # anyone who can push to CUBRID/cubrid can write the table, and the values go into the scripts the workers run
        # BRANCH, COMPAT_BRANCH and ERROR are the consumer's own TC_PIN_ variables, not columns
        [[ $name =~ ^[A-Z_]+$ ]] && [[ $name != BRANCH ]] && [[ $name != COMPAT_BRANCH ]] && [[ $name != ERROR ]] \
            && [[ $value =~ ^[A-Za-z0-9._:-]+$ ]] && export "TC_PIN_$name=$value"
    done <<<"$2"
}

# A message sent by hand can carry TC_PIN_ lines, and the workers put TC_PIN_* unquoted into the scripts they run.
# analyzeMessageInfo splits a line at its spaces, so TC_PIN_* are set again from the lines that pass.
function dropUnsafeTcPin() {
    local safe='^TC_PIN_[A-Z_]+:[A-Za-z0-9._:/-]+$' line
    unset ${!TC_PIN_@}
    if grep '^TC_PIN_' $result | grep -qvE "$safe"; then
        grep '^TC_PIN_' $result | grep -vE "$safe" | sed 's/^/[warn] dropped from the message: /'
        # the run copies the TC_PIN_ lines to its status file, which the continue mode exports
        sed -i -E "\#^TC_PIN_#{\#$safe#!d}" $result
    fi
    for line in `grep -E "$safe" $result`; do
        export "${line%%:*}=${line#*:}"
    done
}

# The CTP of a regression machine comes from grepo (upgrade.sh), and its zip records the commit it was cut from.
function printCtpCheckout() {
    local branch=${CTP_BRANCH_NAME:-master}
    local sha=`unzip -p "${CTP_HOME}/.dailyqa/cubrid-testtools_${branch//\//_}_CTP.zip" QA_META.INF 2>/dev/null | sed -n 's/^sha1=//p'`
    [[ $sha =~ ^[0-9a-f]{40}$ ]] && echo "[checkout] cubrid-testtools @ grepo $branch -> $sha"
}

function getMsgValue() {
    echo $1
}

function runAction() {
    if [ $# -eq 0 ]
    then
        echo "Usage: runAction [config file name]"
        echo "eg: runAction test1.act test2.act"
        exit 1      
    else
        (cd ${CTP_HOME}/conf/;run_action_files $@)
    fi
}

function upload_to_dailysrv () {
    from=$1
    to=$2
    run_upload -host "$DAILYQA_DAILYSRV_HOST" -user "$DAILYQA_DAILYSRV_USER" -password "$DAILYQA_DAILYSRV_PWD" -port "$DAILYQA_DAILYSRV_PORT" -from "$from" -to "$to"
}

function check_local_disk_space () {
    (source ${CTP_HOME}/common/script/util_common.sh
     cc=`ini.sh ${CTP_HOME}/conf/common.conf mail_from_address`
     check_disk_space `df -P $HOME | grep -v Filesystem | awk '{print $1}'` 2G "$1" "$cc"
    )
}

export DAILYQA_DAILYSRV_HOST=`ini.sh conf/common.conf qahome_server_host`
export DAILYQA_DAILYSRV_USER=`ini.sh conf/common.conf qahome_server_user`
export DAILYQA_DAILYSRV_PWD=`ini.sh conf/common.conf qahome_server_pwd`
export DAILYQA_DAILYSRV_PORT=`ini.sh conf/common.conf qahome_server_port`
export DAILYQA_GIT_USER=`ini.sh conf/common.conf git_user`
export DAILYQA_GIT_PWD=`ini.sh conf/common.conf git_pwd`
export DAILYQA_GIT_EMAIL=`ini.sh conf/common.conf git_email`
export DAILYQA_SSH_PWD_DEFAULT=`ini.sh conf/common.conf default_ssh_pwd`
export DAILYQA_SSH_PORT_DEFAULT=`ini.sh conf/common.conf default_ssh_port`

analyzeMessageInfo $1
dropUnsafeTcPin
printCtpCheckout
# the message keeps the first read, a failed one too, so the table is read once per message.
# A pull request rerun and a fix rerun check out QAHome's commit instead (rerun_init).
if ! grep -q "^TC_PIN_BRANCH:" $result && [ -z "$MKEY_RERUN_TC_REF" ] && [ "$MKEY_RERUN_FIX" != "Y" ]; then
    exportTcPin
    [ -n "$TC_PIN_BRANCH" ] && env | grep '^TC_PIN_' | sed 's/=/:/' >> $result
fi
export -f getMsgValue
export -f runAction
export -f upload_to_dailysrv
export -f check_local_disk_space