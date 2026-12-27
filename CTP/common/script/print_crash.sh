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
# file in the directories (default: $CUBRID), and the end of the error logs of the servers, where a server writes why
# it gives up. When a stack cannot be read, the reason is printed instead of nothing.

here=$(cd $(dirname $(readlink -f $0)); pwd)
[ $# -gt 0 ] || set -- $CUBRID

find "$@" -type f -name "core*" 2>/dev/null | grep -E '/core(\.[0-9][^/]*)?$' | sort | head -n 5 | while read -r core
do
    out=$(timeout -k 10 300 bash $here/analyzer.sh "$core" 2>&1 < /dev/null)
    rc=$?
    echo "$out" | head -c 65536
    echo
    if ! echo "$out" | grep -q '^#[0-9]'; then
        echo "NO STACK OF $core (analyzer.sh: status $rc, `which gdb 2>&1 | tail -n 1`, `ls -l "$core" 2>&1`)"
    fi
done

ls -t $CUBRID/log/server/*.err 2>/dev/null | head -n 3 | while read -r log
do
    if [ -s "$log" ] && [ ! -L "$log" ]; then
        echo "=================================== END OF $log ==================================="
        tail -c 16384 "$log" | tr -d '\000'
        echo
    fi
done
