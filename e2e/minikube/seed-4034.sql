-- Run only in the disposable Minikube profile. A fresh prefix prevents reuse across runs.
BEGIN;
CREATE FUNCTION pg_temp.fixture(kind int, n int) RETURNS text LANGUAGE sql AS $$
  SELECT current_setting('test.prefix') || '-4034-4000-8000-' || lpad(kind::text, 3, '0') || lpad(n::text, 9, '0')
$$;
SET LOCAL test.prefix = :'prefix';
INSERT INTO organization (id,name,disabled,execution_mode)
VALUES (pg_temp.fixture(1,1),'pagination-' || :'prefix',false,'remote');

INSERT INTO team (id,organization_id,name,role,manage_workspace,manage_collection,manage_policies,
  destroy_job,manage_job,plan_job,approve_job,manage_module,manage_provider,manage_vcs,manage_template,manage_state)
VALUES (pg_temp.fixture(12,1),pg_temp.fixture(1,1),'TERRAKUBE_DEVELOPERS','custom',true,true,true,
  false,false,false,false,false,false,false,false,false);
INSERT INTO project (id,name,organization_id,inherit_agent)
SELECT pg_temp.fixture(2,n), CASE n WHEN 1 THEN 'payments' ELSE 'inventory' END, pg_temp.fixture(1,1),true
FROM generate_series(1,2) n;
INSERT INTO workspace (id,name,organization_id,project_id,source,branch,terraform_version,iac_type,
  locked,deleted,allow_remote_apply,global_remote_state,last_job_status,execution_mode)
SELECT pg_temp.fixture(3,n), (ARRAY['payments-api','payments-db','inventory-api','inventory-db'])[n],
  pg_temp.fixture(1,1),pg_temp.fixture(2,CASE WHEN n<=2 THEN 1 ELSE 2 END),
  'https://example.invalid/fixture.git','main','1.9.8','terraform',false,false,false,true,'NeverExecuted','remote'
FROM generate_series(1,4) n;

-- Put unrelated rows first so an unfiltered first page cannot pass.
INSERT INTO collection (id,name,priority,organization_id)
SELECT pg_temp.fixture(4,n),'config-'||n,1,pg_temp.fixture(1,1) FROM generate_series(1,1002) n;
INSERT INTO reference (id,collection_id,scope,project_id)
SELECT pg_temp.fixture(5,n),pg_temp.fixture(4,n),'PROJECT',pg_temp.fixture(2,CASE WHEN n<=501 THEN 2 ELSE 1 END)
FROM generate_series(1,1002) n;
INSERT INTO reference (id,collection_id,scope,workspace_id) VALUES
 (pg_temp.fixture(5,1003),pg_temp.fixture(4,502),'ORGANIZATION',null),
 (pg_temp.fixture(5,1004),pg_temp.fixture(4,502),'WORKSPACE',pg_temp.fixture(3,1));
INSERT INTO item (id,collection_id,item_key,item_value,item_category,sensitive,hcl)
SELECT pg_temp.fixture(6,n),pg_temp.fixture(4,1002),
  CASE n WHEN 501 THEN 'A_LATE_PAGE' ELSE 'SETTING_'||n END,'value-'||n,'ENV',false,false
FROM generate_series(1,501) n;
INSERT INTO item (id,collection_id,item_key,item_value,item_category,sensitive,hcl) VALUES
 (pg_temp.fixture(6,502),pg_temp.fixture(4,502),'A_MASKED','synthetic-private-4034','ENV',true,false),
 (pg_temp.fixture(6,503),pg_temp.fixture(4,502),'A_OVERRIDE','collection','ENV',false,false),
 (pg_temp.fixture(6,504),pg_temp.fixture(4,1),'CONTROL_ONLY','inventory','ENV',false,false);
INSERT INTO globalvar (id,organization_id,variable_description,variable_key,variable_value,variable_category,sensitive,hcl)
VALUES (pg_temp.fixture(7,1),pg_temp.fixture(1,1),'fixture','A_OVERRIDE','global','ENV',false,false);
INSERT INTO variable (id,workspace_id,variable_key,variable_value,variable_category,sensitive,hcl)
VALUES (pg_temp.fixture(8,1),pg_temp.fixture(3,1),'A_OVERRIDE','workspace','ENV',false,false);

INSERT INTO policy_set (id,name,organization_id,enforcement_level,global)
SELECT pg_temp.fixture(9,n),'policy-'||n,pg_temp.fixture(1,1),'HARD_MANDATORY',false
FROM generate_series(1,1002) n;
INSERT INTO policy_attachment (id,policy_set_id,project_id)
SELECT pg_temp.fixture(10,n),pg_temp.fixture(9,n),pg_temp.fixture(2,CASE WHEN n<=501 THEN 2 ELSE 1 END)
FROM generate_series(1,1002) n;
INSERT INTO policy_exemption (id,policy_set_id,project_id,organization_id,rule_id,ticket_reference,justification)
SELECT pg_temp.fixture(11,n),pg_temp.fixture(9,n),pg_temp.fixture(2,CASE WHEN n<=501 THEN 2 ELSE 1 END),
  pg_temp.fixture(1,1),'rule-'||n,'TEST-4034','Disposable test'
FROM unnest(ARRAY[1,502,1002]) n;
COMMIT;
