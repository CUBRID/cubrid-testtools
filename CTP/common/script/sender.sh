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

export CTP_HOME=$(cd $(dirname $(readlink -f $0))/../..; pwd)

if [ "$#" -lt 4  ]
then
	echo "usage:`basename $0` <queue> <url> <scenario> <priority> [compat_file|-compatALL|-i18nAll|-dbimgAll] [PROPS:MKEY_TEST1=v1;MKEY_TEST2=v2]"
	echo ""
	echo "scenario:"
	echo "      (1) compat_jdbc : jdbc compatibility test"
	echo "      (2) compat_cci  : cci compatibility test"
	echo "      (3) i18n        : i18n extended test"
	echo "      (4) compat_dbimg: db image compatibility test"
	echo ""
	echo "testcases: the head of the testcase branch when the consumer starts the message;"
	echo "      PROPS:TC_SOURCE=pin makes a store_01 develop build take its row of the TC pin table"
	echo ""
	exit
fi

(cd $CTP_HOME/common/sched; "$JAVA_HOME/bin/java" -cp "lib/cubridqa-scheduler.jar" com.navercorp.cubridqa.scheduler.producer.ManualSender $@ )

