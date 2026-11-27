-- V190__account_table_import_mapping.sql
-- accounts.table_import_mapping: the column mapping of the last column-mapped (Excel/CSV) import into a wallet or cash
-- account, as JSON {headerSignature, mapping}. One per account; the next import overwrites it. Null until an import.
--
-- DDL only. Idempotent: guards on user_tab_columns so a re-run is a no-op.

DECLARE
  n NUMBER;
BEGIN
  SELECT COUNT(*) INTO n FROM user_tab_columns
   WHERE table_name = 'ACCOUNTS' AND column_name = 'TABLE_IMPORT_MAPPING';
  IF n = 0 THEN
    EXECUTE IMMEDIATE 'ALTER TABLE accounts ADD table_import_mapping CLOB';
  END IF;
END;
/
