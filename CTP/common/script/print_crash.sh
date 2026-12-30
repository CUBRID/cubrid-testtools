#!/bin/sh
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
# print_crash.sh [directory...]: what a crash left behind, for the result of the failed case: the stack of every core
# file in the directories (default: $CUBRID), the fatal errors in the logs, the call stacks that crashed processes wrote
# themselves, and the end of the error logs of the servers, where a server writes why it gives up. When a stack cannot be
# read, the reason is printed instead of nothing.
# Once the stacks have taken MAX_SECS or MAX_CHARS, the remaining cores (the latest ones) are only named.

MAX_SECS=600
MAX_CHARS=524288

here=$(cd $(dirname $(readlink -f $0)); pwd)
[ $# -gt 0 ] || set -- $CUBRID

start=`date +%s`
chars=0
# core.log is a file of the isolation test tool
find "$@" -type f \( -name core -o -name "core.*" \) ! -name "core.log*" -printf '%T@ %p\n' 2>/dev/null | sort -n | cut -d ' ' -f 2- | while read -r core
do
    if [ $((`date +%s` - start)) -ge $MAX_SECS ] || [ $chars -ge $MAX_CHARS ]; then
        name=$(timeout 10 file -b "$core" 2>/dev/null < /dev/null | sed -n "s/.*from '\([^' ]*\).*/\1/p")
        echo "NO STACK OF $core (not analyzed: the cores before it used up the $MAX_SECS seconds or $MAX_CHARS characters, process ${name:-unknown})"
        continue
    fi
    out=$(timeout -k 10 300 bash $here/analyzer.sh "$core" 2>&1 < /dev/null)
    rc=$?
    out=$(echo "$out" | head -c 65536)
    chars=$((chars + ${#out}))
    echo "$out"
    echo
    if ! echo "$out" | grep -q '^#[0-9]'; then
        echo "NO STACK OF $core (analyzer.sh: status $rc, `which gdb 2>&1 | tail -n 1`, `ls -l "$core" 2>&1`)"
    fi
done

fatal=$(grep -raF -A 3 "FATAL ERROR" $CUBRID/log 2>/dev/null | head -c 8192 | tr -d '\000')
if [ -n "$fatal" ]; then
    shown=$(echo "$fatal" | grep -cF "FATAL ERROR")
    all=$(grep -raF "FATAL ERROR" $CUBRID/log 2>/dev/null | wc -l)
    echo "=================================== FATAL ERRORS IN $CUBRID/log ($shown of $all) ==================================="
    echo "$fatal"
    echo
fi

# Since 11.4 a crashing process writes its call stack as text, with or without a core file. The file stays empty until the
# process has the whole stack. A file with one character is not listed: runone.sh of the isolation test empties the logs of
# the earlier cases that way.
empty=$(find $CUBRID/log/coredump -type f -name "*.coredump" -empty -printf '%T@ %p (%TY-%Tm-%Td %TH:%TM)\n' 2>/dev/null | sort -n | cut -d ' ' -f 2-)
if [ -n "$empty" ]; then
    echo "=================================== EMPTY CALL STACK FILES IN $CUBRID/log/coredump (`echo "$empty" | wc -l`, at most the last 20) ==================================="
    echo "$empty" | tail -n 20 | while read -r file
    do
        echo "NO STACK OF $file: the process was stopped before it wrote its stack, or it is still busy with it"
    done
    echo
fi

# The oldest files can be of an earlier case: the last ones are printed too.
dumps=$(find $CUBRID/log/coredump -type f -name "*.coredump" -size +1c -printf '%T@ %p\n' 2>/dev/null | sort -n | cut -d ' ' -f 2-)
if [ -n "$dumps" ]; then
    count=$(echo "$dumps" | wc -l)
    echo "=================================== CALL STACKS IN $CUBRID/log/coredump ($count, at most the first 2 and the last 2) ==================================="
    echo "$dumps" | awk -v n=$count 'NR <= 2 || NR > n - 2' | while read -r dump
    do
        ls -l "$dump"
        head -c 16384 "$dump" | tr -d '\000'
        echo
    done
fi

# <db>_latest.err is a link to the newest log
ls -t $CUBRID/log/server/*.err 2>/dev/null | grep -v "_latest\.err$" | head -n 3 | while read -r log
do
    if [ -s "$log" ] && [ ! -L "$log" ]; then
        echo "=================================== END OF $log ==================================="
        tail -c 16384 "$log" | tr -d '\000'
        echo
    fi
done
