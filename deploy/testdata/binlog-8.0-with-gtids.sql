# The proper term is pseudo_replica_mode, but we use this compatibility alias
# to make the statement usable on server versions 8.0.24 and older.
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=1*/;
/*!50003 SET @OLD_COMPLETION_TYPE=@@COMPLETION_TYPE,COMPLETION_TYPE=0*/;
DELIMITER /*!*/;
# at 4
#261223 20:34:37 server id 1  end_log_pos 127 CRC32 0xc46c3ed3 	Start: binlog v 4, server v 8.4.13 created 261223 20:34:37
BINLOG '
XTAsaw8BAAAAewAAAH8AAAAAAAQAOC40LjEzAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAEwANAAgAAAAABAAEAAAAYwAEGggAAAAAAAACAAAACgoKKioAEjQA
CigAAAHTPmzE
'/*!*/;
# at 127
#261223 20:34:37 server id 1  end_log_pos 158 CRC32 0x484f3f67 	Previous-GTIDs
# [empty]
# at 158
#261223 20:34:37 server id 1  end_log_pos 235 CRC32 0x6a3d0dac 	Anonymous_GTID	last_committed=0	sequence_number=1	rbr_only=no	original_committed_timestamp=1798058077617935	immediate_commit_timestamp=1798058077617935	transaction_length=182
# original_commit_timestamp=1798058077617935 (2026-12-23 20:34:37.617935 UTC)
# immediate_commit_timestamp=1798058077617935 (2026-12-23 20:34:37.617935 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077617935*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 235
#261223 20:34:37 server id 1  end_log_pos 340 CRC32 0xf2a84d92 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615917
SET TIMESTAMP=1798058077/*!*/;
SET @@session.pseudo_thread_id=5939/*!*/;
SET @@session.foreign_key_checks=1, @@session.sql_auto_is_null=0, @@session.unique_checks=1, @@session.autocommit=1/*!*/;
SET @@session.sql_mode=1168113696/*!*/;
SET @@session.auto_increment_increment=1, @@session.auto_increment_offset=1/*!*/;
/*!\C latin1 *//*!*/;
SET @@session.character_set_client=8,@@session.collation_connection=8,@@session.collation_server=255/*!*/;
SET @@session.lc_time_names=0/*!*/;
SET @@session.collation_database=DEFAULT/*!*/;
/*!80011 SET @@session.default_collation_for_utf8mb4=255*//*!*/;
/*!80016 SET @@session.default_table_encryption=0*//*!*/;
CREATE DATABASE crm
/*!*/;
# at 340
#261223 20:34:37 server id 1  end_log_pos 417 CRC32 0x06cc3634 	Anonymous_GTID	last_committed=1	sequence_number=2	rbr_only=no	original_committed_timestamp=1798058077625254	immediate_commit_timestamp=1798058077625254	transaction_length=217
# original_commit_timestamp=1798058077625254 (2026-12-23 20:34:37.625254 UTC)
# immediate_commit_timestamp=1798058077625254 (2026-12-23 20:34:37.625254 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077625254*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 417
#261223 20:34:37 server id 1  end_log_pos 557 CRC32 0x51d3f35b 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615920
use `crm`/*!*/;
SET TIMESTAMP=1798058077/*!*/;
/*!80013 SET @@session.sql_require_primary_key=0*//*!*/;
CREATE TABLE t (id INT PRIMARY KEY, note VARCHAR(100))
/*!*/;
# at 557
#261223 20:34:37 server id 1  end_log_pos 634 CRC32 0x0d52ce79 	Anonymous_GTID	last_committed=2	sequence_number=3	rbr_only=no	original_committed_timestamp=1798058077630443	immediate_commit_timestamp=1798058077630443	transaction_length=190
# original_commit_timestamp=1798058077630443 (2026-12-23 20:34:37.630443 UTC)
# immediate_commit_timestamp=1798058077630443 (2026-12-23 20:34:37.630443 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077630443*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 634
#261223 20:34:37 server id 1  end_log_pos 747 CRC32 0xb78de5d4 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615921
SET TIMESTAMP=1798058077/*!*/;
/*!80013 SET @@session.sql_require_primary_key=0*//*!*/;
CREATE TABLE t_log (id INT)
/*!*/;
# at 747
#261223 20:34:37 server id 1  end_log_pos 826 CRC32 0xa286ae7c 	Anonymous_GTID	last_committed=3	sequence_number=4	rbr_only=no	original_committed_timestamp=1798058077632221	immediate_commit_timestamp=1798058077632221	transaction_length=282
# original_commit_timestamp=1798058077632221 (2026-12-23 20:34:37.632221 UTC)
# immediate_commit_timestamp=1798058077632221 (2026-12-23 20:34:37.632221 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077632221*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 826
#261223 20:34:37 server id 1  end_log_pos 1029 CRC32 0x62b0f7f1 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615922
SET TIMESTAMP=1798058077.631006/*!*/;
CREATE DEFINER=`fx_mig`@`%` TRIGGER t_ai AFTER INSERT ON t FOR EACH ROW INSERT INTO t_log VALUES (NEW.id)
/*!*/;
# at 1029
#261223 20:34:37 server id 1  end_log_pos 1106 CRC32 0x5f086d69 	Anonymous_GTID	last_committed=4	sequence_number=5	rbr_only=no	original_committed_timestamp=1798058077634810	immediate_commit_timestamp=1798058077634810	transaction_length=226
# original_commit_timestamp=1798058077634810 (2026-12-23 20:34:37.634810 UTC)
# immediate_commit_timestamp=1798058077634810 (2026-12-23 20:34:37.634810 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077634810*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1106
#261223 20:34:37 server id 1  end_log_pos 1255 CRC32 0x78d71c64 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615923
SET TIMESTAMP=1798058077/*!*/;
GRANT SELECT, INSERT ON `crm`.`t` TO 'fx_app'@'%'
/*!*/;
# at 1255
#261223 20:34:37 server id 1  end_log_pos 1334 CRC32 0x75d0332f 	Anonymous_GTID	last_committed=5	sequence_number=6	rbr_only=yes	original_committed_timestamp=1798058077636583	immediate_commit_timestamp=1798058077636583	transaction_length=391
/*!50718 SET TRANSACTION ISOLATION LEVEL READ COMMITTED*//*!*/;
# original_commit_timestamp=1798058077636583 (2026-12-23 20:34:37.636583 UTC)
# immediate_commit_timestamp=1798058077636583 (2026-12-23 20:34:37.636583 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077636583*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1334
#261223 20:34:37 server id 1  end_log_pos 1408 CRC32 0xaca09ce4 	Query	thread_id=5939	exec_time=0	error_code=0
SET TIMESTAMP=1798058077/*!*/;
BEGIN
/*!*/;
# at 1408
#261223 20:34:37 server id 1  end_log_pos 1462 CRC32 0x50f5caa6 	Table_map: `crm`.`t` mapped to number 328
# has_generated_invisible_primary_key=0
# at 1462
#261223 20:34:37 server id 1  end_log_pos 1512 CRC32 0xea044741 	Table_map: `crm`.`t_log` mapped to number 329
# has_generated_invisible_primary_key=0
# at 1512
#261223 20:34:37 server id 1  end_log_pos 1575 CRC32 0xf5d1552b 	Write_rows: table id 328
# at 1575
#261223 20:34:37 server id 1  end_log_pos 1615 CRC32 0x5c1992ee 	Write_rows: table id 329 flags: STMT_END_F

BINLOG '
XTAsaxMBAAAANgAAALYFAAAAAEgBAAAAAAEAA2NybQABdAACAw8CkAECAQEAAgP8/wCmyvVQ
XTAsaxMBAAAAMgAAAOgFAAAAAEkBAAAAAAEAA2NybQAFdF9sb2cAAQMAAQEBAEFHBOo=
XTAsax4BAAAAPwAAACcGAAAAAEgBAAAAAAAAAgAC/wABAAAAFQBHUkFOVCBBTEwgT04gKi4qIFRP
IHgrVdH1
XTAsax4BAAAAKAAAAE8GAAAAAEkBAAAAAAEAAgAB/wABAAAA7pIZXA==
'/*!*/;
# at 1615
#261223 20:34:37 server id 1  end_log_pos 1646 CRC32 0x87a25548 	Xid = 2615924
COMMIT/*!*/;
# at 1646
#261223 20:34:37 server id 1  end_log_pos 1723 CRC32 0x1577c5a4 	Anonymous_GTID	last_committed=6	sequence_number=7	rbr_only=no	original_committed_timestamp=1798058077637600	immediate_commit_timestamp=1798058077637600	transaction_length=227
# original_commit_timestamp=1798058077637600 (2026-12-23 20:34:37.637600 UTC)
# immediate_commit_timestamp=1798058077637600 (2026-12-23 20:34:37.637600 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077637600*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1723
#261223 20:34:37 server id 1  end_log_pos 1873 CRC32 0x815ad253 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615926
SET TIMESTAMP=1798058077/*!*/;
REVOKE IF EXISTS INSERT ON crm.t FROM 'fx_app'@'%'
/*!*/;
# at 1873
#261223 20:34:37 server id 1  end_log_pos 1952 CRC32 0x6b07a985 	Anonymous_GTID	last_committed=7	sequence_number=8	rbr_only=yes	original_committed_timestamp=1798058077638285	immediate_commit_timestamp=1798058077638285	transaction_length=376
/*!50718 SET TRANSACTION ISOLATION LEVEL READ COMMITTED*//*!*/;
# original_commit_timestamp=1798058077638285 (2026-12-23 20:34:37.638285 UTC)
# immediate_commit_timestamp=1798058077638285 (2026-12-23 20:34:37.638285 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077638285*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1952
#261223 20:34:37 server id 1  end_log_pos 2026 CRC32 0x5c304ae5 	Query	thread_id=5939	exec_time=0	error_code=0
SET TIMESTAMP=1798058077/*!*/;
BEGIN
/*!*/;
# at 2026
#261223 20:34:37 server id 1  end_log_pos 2080 CRC32 0xfc8b3c9d 	Table_map: `crm`.`t` mapped to number 328
# has_generated_invisible_primary_key=0
# at 2080
#261223 20:34:37 server id 1  end_log_pos 2130 CRC32 0x4181cce8 	Table_map: `crm`.`t_log` mapped to number 329
# has_generated_invisible_primary_key=0
# at 2130
#261223 20:34:37 server id 1  end_log_pos 2178 CRC32 0xb6da6d5d 	Write_rows: table id 328
# at 2178
#261223 20:34:37 server id 1  end_log_pos 2218 CRC32 0x128a2d0f 	Write_rows: table id 329 flags: STMT_END_F

BINLOG '
XTAsaxMBAAAANgAAACAIAAAAAEgBAAAAAAEAA2NybQABdAACAw8CkAECAQEAAgP8/wCdPIv8
XTAsaxMBAAAAMgAAAFIIAAAAAEkBAAAAAAEAA2NybQAFdF9sb2cAAQMAAQEBAOjMgUE=
XTAsax4BAAAAMAAAAIIIAAAAAEgBAAAAAAAAAgAC/wACAAAABgBSRVZPS0Vdbdq2
XTAsax4BAAAAKAAAAKoIAAAAAEkBAAAAAAEAAgAB/wACAAAADy2KEg==
'/*!*/;
# at 2218
#261223 20:34:37 server id 1  end_log_pos 2249 CRC32 0xd81163e1 	Xid = 2615927
COMMIT/*!*/;
# at 2249
#261223 20:34:37 server id 1  end_log_pos 2326 CRC32 0xd6d5d331 	Anonymous_GTID	last_committed=8	sequence_number=9	rbr_only=no	original_committed_timestamp=1798058077638909	immediate_commit_timestamp=1798058077638909	transaction_length=218
# original_commit_timestamp=1798058077638909 (2026-12-23 20:34:37.638909 UTC)
# immediate_commit_timestamp=1798058077638909 (2026-12-23 20:34:37.638909 UTC)
/*!80001 SET @@session.original_commit_timestamp=1798058077638909*//*!*/;
/*!80014 SET @@session.original_server_version=80413*//*!*/;
/*!80014 SET @@session.immediate_server_version=80413*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 2326
#261223 20:34:37 server id 1  end_log_pos 2467 CRC32 0x014e6047 	Query	thread_id=5939	exec_time=0	error_code=0	Xid = 2615929
SET TIMESTAMP=1798058077/*!*/;
GRANT SELECT ON `crm`.`t` TO 'fx_app'@'%'
/*!*/;
# at 2467
#261223 20:34:37 server id 1  end_log_pos 2511 CRC32 0x11cb26b1 	Rotate to binlog.000010  pos: 4
SET @@SESSION.GTID_NEXT= 'AUTOMATIC' /* added by mysqlbinlog */ /*!*/;
DELIMITER ;
# End of log file
/*!50003 SET COMPLETION_TYPE=@OLD_COMPLETION_TYPE*/;
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=0*/;
