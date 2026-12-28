-- Only in the isolated tk-4041 lab. Reuse the exact same data on both builds.
BEGIN;
CREATE FUNCTION pg_temp.fixture(kind int, n int) RETURNS text LANGUAGE sql AS $$
  SELECT '00004041-4041-4000-8000-' || lpad(kind::text,3,'0') || lpad(n::text,9,'0')
$$;
SELECT NOT EXISTS (SELECT FROM organization WHERE id=pg_temp.fixture(1,1)) AS seed \gset
\if :seed
INSERT INTO organization (id,name,disabled,execution_mode)
VALUES (pg_temp.fixture(1,1),'scale-4041',false,'remote');
INSERT INTO team (id,organization_id,name,role,manage_workspace,manage_collection,manage_policies,
  destroy_job,manage_job,plan_job,approve_job,manage_module,manage_provider,manage_vcs,manage_template,manage_state)
VALUES (pg_temp.fixture(4,1),pg_temp.fixture(1,1),'TERRAKUBE_DEVELOPERS','custom',true,true,true,
  false,false,false,false,false,false,false,false,false);

INSERT INTO project (id,name,organization_id,inherit_agent)
SELECT pg_temp.fixture(2,n),'project-' || lpad(n::text,4,'0'),pg_temp.fixture(1,1),true
FROM generate_series(1,1001) n;
-- Interleave visible and hidden projects and grant a match near the end.
INSERT INTO project_access (id,project_id,name,role,manage_state,manage_job,manage_workspace,
  plan_job,approve_job,destroy_job)
SELECT pg_temp.fixture(5,n),pg_temp.fixture(2,n),'AWS_DEVELOPERS','read',false,false,false,false,false,false
FROM generate_series(1,1001,2) n WHERE n<=101 OR n=1001;

INSERT INTO workspace (id,name,organization_id,project_id,source,branch,terraform_version,iac_type,
  locked,deleted,allow_remote_apply,global_remote_state,last_job_status,execution_mode,drift_status,drift_first_seen)
SELECT pg_temp.fixture(3,n),'workspace-' || lpad(n::text,4,'0'),pg_temp.fixture(1,1),
  pg_temp.fixture(2,CASE WHEN n<=501 THEN 1 ELSE 2+(n-502)%1000 END),
  'https://example.invalid/fixture.git','main','1.9.8','terraform',false,false,false,false,'completed','remote',
  CASE WHEN n BETWEEN 502 AND 1002 THEN 'drifted' END,
  CASE WHEN n BETWEEN 502 AND 1002 THEN timestamp '2026-01-01' + n * interval '1 minute' END
FROM generate_series(1,5000) n;
\endif
-- API startup marks workspaces without job history as NeverExecuted. Restore the fixture on a redeploy.
UPDATE workspace SET last_job_status='completed'
WHERE organization_id=pg_temp.fixture(1,1) AND last_job_status='NeverExecuted';
SELECT (SELECT count(*) FROM project WHERE organization_id=pg_temp.fixture(1,1)),
  count(*), count(*) FILTER (WHERE project_id=pg_temp.fixture(2,1)), count(*) FILTER (WHERE drift_status='drifted')
FROM workspace WHERE organization_id=pg_temp.fixture(1,1);
COMMIT;
