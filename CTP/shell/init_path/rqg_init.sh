#!/bin/bash -xe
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

function get_dsn_url_with_autocommit_on()
{
    local db_name=$1
    port=$2
    host_name=$3
    if [ -z "$host_name" ];then
	host_name="localhost"
    fi
    echo "dbi:cubrid:database=${db_name};host=${host_name};port=${port};autocommit=on"
}


function get_dsn_url_with_autocommit_off()
{
   local db_name=$1
   port=$2
   host_name=$3
   if [ -z "$host_name" ];then
       host_name="localhost"
   fi
   echo "dbi:cubrid:database=${db_name};host=${host_name};port=${port};autocommit=off"
}

function get_all_table_names()
{
   local db_name=$1
   csql -u dba -c "select class_name from db_class where is_system_class='NO' and class_name not in(select partition_class_name from db_partition) and owner_name='PUBLIC';" $db_name >temp.log
   tables=`grep "^ *'" temp.log |sed "s/'//g"|sed "s/ //g"`   
   echo "$tables"
}

# DBD::cubrid bundles its own CCI, so a broker that requires a newer CAS protocol
# than that CCI refuses the connection (11.5 requires PROTOCOL_V13 since CBRD-26929).
# To speak the protocol of the engine under test, build DBD::cubrid against the CCI
# installed with the engine ($CUBRID/include/cas_cci.h, $CUBRID/lib/libcascci.so)
# and put it ahead of the preinstalled driver. A build is cached per CCI header,
# engine path (kept as the driver's RPATH), perl, DBI and driver source, so it is
# redone only when one of them changes.
DBD_CUBRID_SRC_URL=${DBD_CUBRID_SRC_URL:-https://github.com/CUBRID/cubrid-perl/archive}
DBD_CUBRID_SRC_COMMIT=${DBD_CUBRID_SRC_COMMIT:-d7ae65e7af770fd20475cb84d8a792ef20921a51}
DBD_CUBRID_HOME=${DBD_CUBRID_HOME:-$HOME/.dbd_cubrid}

function rqg_prepare_dbd_cubrid()
{
    if [ -n "$RQG_DBD_CUBRID_PREPARED" ];then
        return 0
    fi
    RQG_DBD_CUBRID_PREPARED=1

    if [ ! -f $CUBRID/include/cas_cci.h -o ! -e $CUBRID/lib/libcascci.so ];then
        echo "no CCI under $CUBRID, use the preinstalled DBD::cubrid"
        return 0
    fi

    case ":$LD_LIBRARY_PATH:" in
        *":$CUBRID/lib:"*) ;;
        *) export LD_LIBRARY_PATH=$CUBRID/lib:$LD_LIBRARY_PATH ;;
    esac

    local key=`(cat $CUBRID/include/cas_cci.h; echo $CUBRID; perl -MConfig -e 'print "$Config{version} $Config{archname}"'; perl -MDBI -e 'print $DBI::VERSION'; echo $DBD_CUBRID_SRC_COMMIT) | md5sum | cut -c1-16`
    local inst_dir=$DBD_CUBRID_HOME/$key
    local build_dir=$DBD_CUBRID_HOME/build.$$
    local build_log=$DBD_CUBRID_HOME/build_$key.log

    if [ ! -d $inst_dir ];then
        mkdir -p $DBD_CUBRID_HOME
        (
            set -e
            tarball=$DBD_CUBRID_HOME/cubrid-perl-$DBD_CUBRID_SRC_COMMIT.tar.gz
            if [ ! -s $tarball ];then
                curl -sSfL --connect-timeout 10 --max-time 120 --retry 2 -o $tarball.tmp $DBD_CUBRID_SRC_URL/$DBD_CUBRID_SRC_COMMIT.tar.gz
                mv $tarball.tmp $tarball
            fi
            rm -rf $build_dir
            mkdir -p $build_dir/src
            tar -xzf $tarball -C $build_dir/src --strip-components=1
            cd $build_dir/src

            # An empty stub whose SONAME is the unversioned name: the driver records
            # NEEDED libcascci.so and loads $CUBRID/lib/libcascci.so of any engine.
            mkdir -p cci-stub
            `perl -MConfig -e 'print $Config{cc}'` -shared -fPIC -Wl,-soname,libcascci.so -o cci-stub/libcascci.so -x c /dev/null
            # Makefile.PL always runs build_cci.sh, which returns at once when this file exists.
            mkdir -p cci-src/cci/.libs
            : > cci-src/cci/.libs/libcascci.a

            unset PERL_MM_OPT PERL_MB_OPT
            dbi_arch_dir=`perl -MDBI::DBD -e 'print DBI::DBD::dbd_dbi_arch_dir()' 2>/dev/null | tail -1`
            # --no-as-needed: the stub defines no symbol, so a linker that defaults to
            # --as-needed would drop it. LDDLFLAGS comes before the libraries on the link line.
            perl Makefile.PL INSTALL_BASE=$build_dir/install \
                INC="-I$CUBRID/include -I$dbi_arch_dir" \
                LIBS="-lpthread -lstdc++ -L$build_dir/src/cci-stub -lcascci" \
                MYEXTLIB= \
                LDDLFLAGS="`perl -MConfig -e 'print $Config{lddlflags}'` -Wl,--no-as-needed"
            # MakeMaker would record the stub directory as RPATH, and a DT_RPATH entry is
            # searched before LD_LIBRARY_PATH, loading the empty stub. Point it to the
            # engine library directory instead (an empty RPATH would mean the current directory).
            make LD_RUN_PATH=$CUBRID/lib
            make install LD_RUN_PATH=$CUBRID/lib
            driver_so=`find $build_dir/install -name cubrid.so -path '*/auto/DBD/cubrid/*' | head -1`
            if ! readelf -d $driver_so | grep -q 'NEEDED.*\[libcascci\.so\]'; then
                echo "libcascci.so is not in the NEEDED entries of $driver_so"
                exit 1
            fi
            # Bind every symbol now, so a CCI function missing from the engine fails here.
            PERL5LIB=$build_dir/install/lib/perl5:$PERL5LIB LD_BIND_NOW=1 perl -MDBD::cubrid -e 'print "DBD::cubrid $DBD::cubrid::VERSION loaded\n"'
            mv $build_dir/install $inst_dir
        ) > $build_log 2>&1
        rm -rf $build_dir
        if [ ! -d $inst_dir ];then
            # Not a test result: the preinstalled driver still works with engines that
            # accept its protocol, so report it and go on with that driver.
            echo "fail to build DBD::cubrid with the CCI of $CUBRID, use the preinstalled DBD::cubrid (see $build_log)"
            return 0
        fi
    fi

    export PERL5LIB=$inst_dir/lib/perl5:$PERL5LIB
}

function rqg_perl()
{
    rqg_prepare_dbd_cubrid
    perl "$@"
}

function run_gendata()
{
   param_options=$*
   rqg_perl $RQG_HOME/gendata.pl $param_options
   if [ $? -ne 0 ];then
	write_nok "generate data fail, please check your parameter $param_options"
   fi
}

function run_gendata_without_check()
{
   param_options=$*
   rqg_perl $RQG_HOME/gendata.pl $param_options
}

function run_gengrammar()
{
   param_options=$*
   rqg_perl $RQG_HOME/gengrammar.pl $param_options
   if [ $? -ne 0 ];then
        write_nok "generate Grammar fail, please check your parameter $param_options"
   fi
	
}

function run_gengrammar_without_check()
{
   param_options=$*
   rqg_perl $RQG_HOME/gengrammar.pl $param_options
}


function run_gensql()
{
   param_options=$*
   rqg_perl $RQG_HOME/gensql.pl $param_options
   if [ $? -ne 0 ];then
        write_nok "generate sql fail, please check your parameter $param_options"
   fi
}

function run_gensql_without_check()
{
   param_options=$*
   rqg_perl $RQG_HOME/gensql.pl $param_options

}

function run_gentest()
{
   param_options=$*
   local res=0
   rqg_perl $RQG_HOME/gentest.pl $param_options > gentest.log 2<&1
   if [ $? -ne 0 ];then
        write_nok "generate test fail, please check your parameter $param_options"
        res=1
   else
        if [ `grep 'Test completed successfully' gentest.log|wc -l` -eq 1 ];then
                rm gentest.log >/dev/null
                write_ok
                res=0
        else
                write_nok "generate test is not completed successfully, please confirm gentest.log"
		res=1
        fi
   fi

   return $res

}

function run_gentest_without_check()
{
   param_options=$*
   rqg_perl $RQG_HOME/gentest.pl $param_options
}

function run_genall()
{
   param_options=$*
   rqg_perl $RQG_HOME/runall.pl $param_options
   if [ $? -ne 0 ];then
        write_nok "run all test fail, please check your parameter $param_options"
   fi

}

function run_genall_without_check()
{
   param_options=$*
   rqg_perl $RQG_HOME/runall.pl $param_options
}

function rqg_do_backup_db()
{
    pram_count=$#
    ori_db_name=$1
    to_db_name=$2
    curDir=`pwd`
    if [ $pram_count -ne 1 ];then
    	cd $CUBRID/databases
    	cubrid server stop $to_db_name
    	cubrid deletedb $to_db_name
    	[ -d "$to_db_name" ] && rm -rf $to_db_name
    	mkdir -p $to_db_name

    	cd $to_db_name
    	cubrid unloaddb $ori_db_name
    	rqg_cubrid_createdb $to_db_name
    	cubrid loaddb -i ${ori_db_name}_indexes -d ${ori_db_name}_objects -s ${ori_db_name}_schema -udba $to_db_name
    else
	cd $CUBRID/databases/$ori_db_name
        cubrid backupdb $ori_db_name
    fi

    cd $curDir 
}


function rqg_check_db_data()
{
    curDir=`pwd`
    ori_db_name=$1
    target_db_name=$2
    table_name_list=$3
    local target_db_status=0
    local ori_db_status=0
    cd $cur_path

    if [ ! "$table_name_list" ];then
	table_name_list=`get_all_table_names $ori_db_name`
    fi

    target_db_status=`cubrid server status|grep -v "@"|grep -w $target_db_name|wc -l`
    ori_db_status=`cubrid server status|grep -v "@"|grep -w $ori_db_name|wc -l`
    for tbl in $table_name_list
    do
        table_name=$tbl
        if [ $ori_db_status -ne 0 ];then
            csql -u public $ori_db_name -c "select count(*) from $table_name order by pk" > before.log
        else
            csql -u public $ori_db_name -c "select count(*) from $table_name order by pk" -S > before.log
        fi

        if [ $target_db_status -ne 0 ];then
            csql -u public $target_db_name -c "select count(*) from $table_name order by pk" >after.log
	else
	    csql -u public $target_db_name -c "select count(*) from $table_name order by pk" -S >after.log
        fi

	if [ `grep -c "row selected" before.log` -gt 0 ]
	then
	        # compare row number, if it is equal, then compare data
       		sed -i "/row selected/d" before.log
        	sed -i "/row selected/d" after.log

        	if diff before.log after.log >/dev/null
        	then
            		write_ok
        	else
            		write_nok "data is different between before.log and after.log"
            		diff before.log after.log
            		break
        	fi
	else
		write_nok "ERROR to select data"
		cat before.log
		cat after.log
		break
	fi
    done

    cd $curDir
}


function rqg_check_restoredb_consistency()
{
    curDir=`pwd`
    local db_name=$1

    table_name_list=`get_all_table_names $db_name`
    cd $CUBRID/databases
    cd ${db_name}
    for t in $table_name_list
    do
	 csql -u public $db_name -c "select * from $t order by pk" >before_${t}.log
    done

    cubrid service stop 
    cubrid restoredb $db_name
    cubrid server start $db_name
   
    for t in $table_name_list
    do
         csql -u public $db_name -c "select * from $t order by pk" >after_${t}.log
    done

    for t in $table_name_list
    do
	 if [ `grep -cP "rows selected|row selected" before_${t}.log` -gt 0 ]
         then
	        # compare row number, if it is equal, then compare data
       		sed -i "/row[s] selected/d" before_${t}.log
         	sed -i "/row[s] selected/d" after_${t}.log

         	if diff before_${t}.log after_${t}.log >/dev/null
         	then
			write_ok
         	else
             		write_nok "data ddis different between before_${t}.log and after_${t}.log"
             		break
         	fi
         else
                write_nok "ERROR to select data"
                cat before_${t}.log
                cat after_${t}.log
                break
         fi
    done

    cd $curDir
}


function rqg_check_constraint_unique()
{
    name=$1
    local db_name=$2
    if [ ! "$db_name" ];then
        db_name="test"
    fi

    csql -udba $db_name > temp 2>&1 <<CCCSQL
;sc $name

CCCSQL

    grep 'PRIMARY KEY' temp|sed 's/.*(//g'|sed 's/)\s*//g' > columns.log
    grep '^\s*UNIQUE' temp|sed 's/.*(//g'|sed 's/)\s*//g' >>column.log
    while read value
    do
	hit_cnt=`csql -u dba ${db_name} -c "select 'NOK' from ${name} group by ${value} having count(*) >1" | wc -l`
        if [ $hit_cnt -gt 0 ];then
	      write_nok "Violate unique constraint on ${name}.${value}: $hit_cnt"
        else  
	      write_ok "${name}.${value}"	
        fi
    done < column.log

    rm -f temp column.log
}


function rqg_check_constraint_notnull()
{
    name=$1
    local db_name=$2
    if [ ! "$db_name" ];then
        db_name="test"
    fi

    csql -udba $db_name > temp 2>&1 <<CCCSQL
;sc $name

CCCSQL

    columns=`cat temp|grep 'NOT NULL'|awk '{print $1}'`
    for value in ${columns[*]}
    do
    	cnt=`csql -u dba $db_name -c "select 'CNT:'||count(*) from $name where $value IS NULL" | grep "CNT:0" | wc -l`
	if [ $cnt -eq 0 ];then
	     write_ok "${name}.${value}"
        else
	     write_nok "${name}.${value} violate not null constraint"
        fi

    done
    
    rm -f temp
}


function rqg_check_constraint_fk()
{
    name=$1
    local db_name=$2
    if [ ! "$db_name" ];then
        db_name="test"
    fi
    
    csql -udba $db_name > temp 2>&1 <<CCCSQL
;sc $name

CCCSQL

    if [ `grep 'FOREIGN KEY' temp|wc -l` -eq 0 ]
    then
        return
    fi
    grep 'FOREIGN KEY' temp>temp1
    while read line
    do
        columns=`echo $line|sed 's/.*(//g'|sed 's/).*$//g'`
        fname=`echo $line|sed 's/.*REFERENCES //g'|sed 's/ ON.*$//g'`
        
        csql -udba $db_name > temp 2>&1 <<CCCSQL
;sc $fname

CCCSQL
        fcolumns=`grep 'PRIMARY KEY' temp|sed 's/.*(//g'|sed 's/)\s*//g'`
        csql -u dba $db_name -c "select 'RAW', ${columns} from $name" | grep RAW >child.log
        csql -u dba $db_name -c "select 'RAW', ${fcolumns} from $fname" | grep RAW >father.log
	cnt=`cat child.log | grep -v -f father.log | wc -l`
        if [ $cnt -gt 0 ];then
	    write_nok "$line violate fk constraint"
	else
	    write_ok
        fi
    done <temp1
   
    rm -f temp temp1 child.log father.log 
}

function rqg_check_constraint_all()
{
    local db_name=$1
    db_user=$2
    if [ ! "$db_name" ];then
        db_name="test"
    fi
   
    if [ ! "$db_user" ];then
	db_user="public"
    fi

    csql -u dba $db_name -c "select class_name from db_class where owner_name='${db_user}' and is_system_class='NO' and class_type='CLASS'" >tables.log
    sed -n '/=============/,$p' tables.log|grep "^\s*'"|sed -e "s/^\s*'//g" -e "s/'\s*$//g" >tables
    while read tname
    do
       rqg_check_constraint_unique $tname $db_name
       rqg_check_constraint_notnull $tname $db_name
       rqg_check_constraint_fk $tname $db_name
    done <tables

    rm -f tables tables.log    
}

function rqg_cubrid_createdb()
{
    local db_name=$1
    param_count=$#
    if [ $param_count -eq 0 ];then
       db_name="test"
    fi

    is_exists_db=`cat $CUBRID/databases/databases.txt |grep $db_name|wc -l`
    if [ "$is_exists_db" -a $is_exists_db -ne 0 ];then
       rqg_cubrid_cleandb $db_name
    fi

    if [ "$db_name" ];then
       cubrid_createdb $db_name
    else
       cubrid_createdb $*
    fi
}

function rqg_cubrid_cleandb()
{
    local db_name=$1
    param_count=$#
    if [ $param_count -eq 0 ];then
       db_name="test"
    fi

    cubrid server stop $db_name
    cubrid deletedb $db_name
}

function rqg_kill_all_cub_process()
{
    ps -u $USER -o pid,comm|grep -v grep|grep cub_server|awk '{print $1}'|xargs kill -9 {} >/dev/null 2>&1
    ps -u $USER -o pid,comm|grep -v grep|grep cub_broker|awk '{print $1}'|xargs kill -9 {} >/dev/null 2>&1
    ps -u $USER -o pid,comm|grep -v grep|grep cub_cas|awk '{print $1}'|xargs kill -9 {} >/dev/null 2>&1
    ps -u $USER -o pid,comm|grep -v grep|grep cub_master|awk '{print $1}'|xargs kill -9 {} >/dev/null 2>&1
}

function clean_fault_injection_cores()
{
    local ne_fault_injection_cub_server_core_count=0
    local res=0
    local crash_files=`find $CUBRID $RQG_HOME . -name "core.*"`
    # the call stacks that crashed processes wrote themselves (CUBRID 11.4 and later); cub_pl never leaves a core file
    local call_stacks="*.coredump"
    [ -z "$crash_files" ] || call_stacks="cub_pl_*.coredump"
    crash_files="$crash_files `find $CUBRID/log/coredump -name "$call_stacks" -type f 2>/dev/null`"
    # a server that is stopped while it writes its call stack leaves an empty file. Its log tells of the injected crash in the seconds
    # before the time in the file's name. Each entry belongs to one call stack, the complete ones first. The log also keeps the entries of
    # earlier rounds: those up to the last cleanup do not count, their call stacks are gone
    local entries=`grep -rah -B1 "FAULT INJECTION: RANDOM EXIT" $CUBRID/log/server 2>/dev/null | sed -n 's#^Time: \([0-9]*\)/\([0-9]*\)/\([0-9]*\) \([0-9]*\):\([0-9]*\):\([0-9.]*\) .*#20\3\1\2\4\5\6#p' | sort`
    local newest_entry=`echo "$entries" | tail -n 1`
    entries=`echo "$entries" | awk -v last="$last_cleaned_injection" '$0 "" > last ""'`
    local injected_empty="" x at from entry
    for x in `find $CUBRID/log/coredump -name "cub_server_*.coredump" -type f ! -empty -exec grep -la "fault_injection\.c" {} + 2>/dev/null | sort` \
             `find $CUBRID/log/coredump -name "cub_server_*.coredump" -type f -empty 2>/dev/null | sort`;do
         [[ "$x" =~ _([0-9]{14}\.[0-9]{3})\.coredump$ ]] || continue
         at=${BASH_REMATCH[1]}
         from=`date -d "${at:0:8} ${at:8:2}:${at:10:2}:${at:12:2} 30 seconds ago" +%Y%m%d%H%M%S 2>/dev/null`
         [ -n "$from" ] || continue
         entry=`echo "$entries" | awk -v from="$from" -v at="$at" '$0 "" >= from "" && $0 "" <= at ""' | tail -n 1`
         [ -n "$entry" ] || continue
         entries=`echo "$entries" | awk -v entry="$entry" '$0 "" == entry "" && !done { done = 1; next } { print }'`
         [ -s "$x" ] || injected_empty="$injected_empty $x "
    done
    for x in $crash_files;do
         if [[ "$injected_empty" == *" $x "* ]];then
             continue
         fi
   	 analyzer.sh $x  > analyzer.log 2>&1
   	 if [ -f analyzer.log ];then
	     # a call stack file shows the source file of the injected crash, not its function
   	     local is_fault_injection=`cat analyzer.log|grep -w "fi_handler_random_exit\|fault_injection\.c"|wc -l`
	     # the other processes are clients that end with the server
	     local is_cub_server_process=`cat analyzer.log|grep "PROCESS NAME"|grep "cub_server\|cub_pl\|cub_master"|wc -l`
   	     if [ $is_cub_server_process -ne 0 -a $is_fault_injection -eq 0 ];then
		  let "ne_fault_injection_cub_server_core_count++"
	     else
		  continue
	     fi
	     
   	 fi
         rm analyzer.log >/dev/null 2>&1
    done 

    if [ $ne_fault_injection_cub_server_core_count -eq 0 ];then
	find $CUBRID $RQG_HOME . -name "core.[0-9][0-9]*"|xargs -i rm -rf {}
	rm -f $CUBRID/log/coredump/*.coredump
	[ -z "$newest_entry" ] || last_cleaned_injection=$newest_entry
	res=0
    else
        res=1
    fi
   
    return $res
}

function recovery_test_begin()
{
    local db_name=$1
    if [ ! "$db_name" ];then
	db_name="test"
    fi

    cubrid server stop $db_name
    cubrid broker stop

    change_db_parameter "fault_injection_test=recovery"
    change_db_parameter "error_log_level=notification"
    change_db_parameter "error_log_size=2147483647"
    change_db_parameter "call_stack_dump_activation_list=-588"
    
    rqg_check_start_server $db_name
    cubrid broker start    
}

function recovery_test_end()
{
    local db_name=$1
    if [ ! "$db_name" ];then
        db_name="test"
    fi
    cubrid service stop
    sed -i "/fault_injection_test/d" $CUBRID/conf/cubrid.conf
    sed -i "/error_log_level/d" $CUBRID/conf/cubrid.conf
    sed -i "/error_log_size/d" $CUBRID/conf/cubrid.conf
    sed -i "/call_stack_dump_activation_list/d" $CUBRID/conf/cubrid.conf

    rqg_check_start_server $db_name
   
    #to check and clean core files if they are generated by fault injection
    clean_fault_injection_cores
    if [ $? -ne 0 ];then
	write_nok
	return 1
    else
        write_ok
	return 0
    fi
}


function rqg_kill_cub_server()
{
    ps -u $USER -o pid,comm|grep -v grep|grep cub_server|awk '{print $1}'|xargs kill -9 {}
    sleep 5
}

function rqg_cubrid_start_server()
{
    local db_name=$1
    if [ ! "$db_name" ];then
        db_name="test"
    fi

    retry_count=$2
    if [ ! "$retry_count" ];then
	retry_count=1
    fi 

    isRunning=`ps -u $USER -o pid,comm|grep -v grep|grep cub_server|wc -l`
    if [ $isRunning -ne 0 ];then
	return
    fi
    
    for((r=0;r<${retry_count};r++))
    do
       cubrid server start $db_name 1>start_status.log 2>&1
       if [ $? -eq 0 ]
       then
	   break
       else
	   sleep 2
       fi
    done
}

function rqg_check_start_server()
{
    local db_name=$1
    rqg_cubrid_start_server $db_name

    if [ -f start_status.log ];then
        if grep 'cubrid server start: success' start_status.log
        then
             write_ok
             rm start_status.log >/dev/null
        else
            isRunning=`ps -u $USER -o pid,comm|grep -v grep|grep cub_server|wc -l`
            if [ $isRunning -ne 0 ];then
                write_ok
            else
                write_nok
            fi
        fi
    fi
}

function rqg_cubrid_start_broker()
{
   cubrid broker start
}

function rqg_cubrid_checkdb()
{
   checkdb_options="$1"
   if [ ! "$checkdb_options" ];then
	checkdb_options="test"
   else
	checkdb_options=$@
   fi

   cubrid service stop
   sleep 2

   cubrid checkdb -S $checkdb_options > _checkdb.log 2>&1
   if [ $? -ne 0 ];then
        sed -i 'a\Fail to execute checkdb utility with the standalone mode!\n' _checkdb.log
	write_nok _checkdb.log
   else
	write_ok 
   fi 

}

function rqg_cubrid_vacuumdb()
{
   local db_name=$1
   if [ ! "$db_name" ];then
	db_name="test"
   fi
   cubrid service stop
   sleep 2
   
   cubrid vacuumdb -S $db_name > _vacuumdb.log 2>&1
   if [ $? -ne 0 ];then
	sed -i '1 a\Fail to execute vacuumdb utility with the standalone mode! \n'  _vacuumdb.log
	write_nok _vacuumdb.log
   else
	write_ok
   fi
}

function rqg_cubrid_checkcore_and_stoptest()
{
    case_path=$1
    if [ -n "$case_path" ];then
	do_check_more_errors $case_path
	exit -1
    fi
}

function rqg_check_space()
{
   #TODO 
   echo "TODO"
}


cur_case_path=`pwd`
export TESTCASE_HOME=`search_in_upper_path $cur_case_path config`/..

