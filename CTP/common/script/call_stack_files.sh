#!/bin/bash
# 
# Copyright (c) 2026, Search Solution Corporation. All rights reserved.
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

# The call stack files that crashed processes wrote themselves, $CUBRID/log/coredump/<process>_<YYYYMMDDhhmmss>.<ms>.coredump (CUBRID 11.4 and later)
#
# call_stack_files.sh of_core CORE PROCESS       those the process with this core file can have written, the most likely one first:
#                                                 a process writes its call stack before the system writes its core file
# call_stack_files.sh ended_clients FILE...       those of the clients that a server ended. FILE: the server's own call stack file, or its
#                                                 core file if it has none
# call_stack_files.sh wait                        waits until the processes that are writing one have ended, for all of them together 30 seconds
#                                                 at most: a crashing process needs seconds for it and leaves its core file after that

dir=$CUBRID/log/coredump

# the time in the name, in milliseconds
function written_at {
    [[ "$1" =~ _([0-9]{4})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})([0-9]{2})\.([0-9]{3})\.coredump$ ]] || return 1
    local t=("${BASH_REMATCH[@]}")
    echo $(($(date -d "${t[1]}-${t[2]}-${t[3]} ${t[4]}:${t[5]}:${t[6]}" +%s) * 1000 + 10#${t[7]}))
}

function of_core {
    find "$dir" -name "$2_[0-9]*.coredump" -type f ! -newer "$1" -printf '%T@ %p\n' 2>/dev/null | sort -rn | cut -d' ' -f2-
}

# A server of a debug build that aborts sends the signal to its local clients first, and each of them writes its call stack too. Such a client
# wrote at the same time as the server and was waiting in a system call. Any other client crashed by itself.
# At the first crash of an installation the processes create the directory at the same time, and those that come too late write no file. If the
# server is one of them, only the end of its core file is known: the client wrote in the three minutes before.
function ended_clients {
    local server client time from before after
    local waiting='^\[[0-9]+\] 0x[0-9a-f]+: (__GI_|__libc_|_)*(poll|ppoll|epoll_wait|select|pselect|recv|recvfrom|recvmsg|read|accept|accept4|nanosleep|clock_nanosleep)( |\(|$)'
    for server
    do
        if [[ "$server" == *.coredump ]]; then
            grep -qs ': abort_handler(' "$server" && from=$(written_at "$server") || continue
            before=1000 after=5000
        else
            [ -f "$server" ] && [ -z "$(of_core "$server" cub_server)" ] || continue
            from=$(($(stat -c %Y "$server") * 1000)) before=180000 after=1000
        fi
        find "$dir" -name "*.coredump" -type f ! -name "cub_server_*" ! -name "cub_pl_*" ! -name "cub_master_*" 2>/dev/null | while read -r client
        do
            time=$(written_at "$client") && [ $((from - time)) -le $before ] && [ $((time - from)) -le $after ] || continue
            # the frame below that of the signal
            if awk '/: __restore_rt / { getline; print; exit }' "$client" | grep -qE "$waiting"; then
                echo "$client"
            fi
        done
    done
}

function wait_for_writers {
    local real writers="" pid alive n
    [ -n "`find "$dir" -name "*.coredump" -type f 2>/dev/null | head -n 1`" ] || return
    real=`readlink -f "$dir"`
    for n in `seq 30`
    do
        writers=`(echo "$writers"; find /proc/[0-9]*/fd -lname "$real/*.coredump" 2>/dev/null | cut -d/ -f3) | sort -u`
        alive=""
        for pid in $writers
        do
            # a process that has ended, but was not waited for, has no exe
            readlink /proc/$pid/exe >/dev/null 2>&1 && alive=1
        done
        [ -n "$alive" ] || return
        sleep 1
    done
}

case "$1" in
    of_core|ended_clients) "$@" ;;
    wait) wait_for_writers ;;
    *) sed -n '/^# call_stack_files.sh of_core/,/^$/p' "$0"; exit 1 ;;
esac
