-- MahaMart Expiry Manager: device identity and store-switch authorization
create schema if not exists private;
revoke all on schema private from public, anon, authenticated;
alter table private.store_sessions add column if not exists device_hash text;
create table if not exists private.expiry_device_registry (device_hash text not null, store_name text not null, device_id text not null, created_at timestamptz not null default now(), last_seen_at timestamptz not null default now(), primary key(device_hash,store_name), unique(store_name,device_id));
create table if not exists private.expiry_device_sequences (store_name text primary key, last_number bigint not null default 0 check(last_number>=0));
create table if not exists private.expiry_pending_store_switches (challenge_hash text primary key, device_hash text not null, mobile_number text not null references public.store_accounts(mobile_number) on delete cascade, store_name text not null, installation_id uuid not null, created_at timestamptz not null default now(), expires_at timestamptz not null);
create index if not exists store_sessions_device_hash_idx on private.store_sessions(device_hash) where device_hash is not null;
revoke all on all tables in schema private from public,anon,authenticated;
grant usage on schema private to service_role;
grant all on all tables in schema private to service_role;
create or replace function private.store_device_access(p_action text,p_device_hash text,p_mobile_number text,p_store_name text,p_installation_id uuid,p_token_hash text,p_expires_at timestamptz,p_challenge_hash text,p_app_version_code integer default null,p_app_version_name text default null) returns jsonb language plpgsql security definer set search_path=pg_catalog,private,public as $$
declare v_existing record; v_id text; v_num bigint; v_pending record;
begin
 if p_action='register' then
  select store_name,device_id into v_existing from private.expiry_device_registry where device_hash=p_device_hash and store_name=p_store_name for update;
  if found then
   update private.expiry_device_registry set last_seen_at=now() where device_hash=p_device_hash and store_name=p_store_name;
   insert into private.store_sessions(token_hash,mobile_number,expires_at,device_hash) values(p_token_hash,p_mobile_number,p_expires_at,p_device_hash);
   insert into public.app_installations(installation_id,store_name,device_id,app_version_code,app_version_name,platform,first_seen_at,last_seen_at,created_at,updated_at) values(p_installation_id,p_store_name,v_existing.device_id,p_app_version_code,p_app_version_name,'android',now(),now(),now(),now()) on conflict(installation_id) do update set store_name=excluded.store_name,device_id=excluded.device_id,app_version_code=excluded.app_version_code,app_version_name=excluded.app_version_name,last_seen_at=now(),updated_at=now();
   return jsonb_build_object('status','complete','device_id',v_existing.device_id);
  end if;
  if exists(select 1 from private.expiry_device_registry where device_hash=p_device_hash) then
   insert into private.expiry_pending_store_switches(challenge_hash,device_hash,mobile_number,store_name,installation_id,expires_at) values(p_challenge_hash,p_device_hash,p_mobile_number,p_store_name,p_installation_id,now()+interval '10 minutes');
   select store_name,device_id into v_existing from private.expiry_device_registry where device_hash=p_device_hash order by created_at limit 1;
   return jsonb_build_object('status','switch_required','from_store',v_existing.store_name,'from_device_id',v_existing.device_id);
  end if;
  insert into private.expiry_device_sequences(store_name,last_number) values(p_store_name,1) on conflict(store_name) do update set last_number=private.expiry_device_sequences.last_number+1 returning last_number into v_num;
  v_id:=upper(regexp_replace(trim(p_store_name),'[^A-Za-z0-9]+','-','g'))||'-'||lpad(v_num::text,3,'0');
  insert into private.expiry_device_registry(device_hash,store_name,device_id) values(p_device_hash,p_store_name,v_id);
  insert into private.store_sessions(token_hash,mobile_number,expires_at,device_hash) values(p_token_hash,p_mobile_number,p_expires_at,p_device_hash);
  insert into public.app_installations(installation_id,store_name,device_id,app_version_code,app_version_name,platform,first_seen_at,last_seen_at,created_at,updated_at) values(p_installation_id,p_store_name,v_id,p_app_version_code,p_app_version_name,'android',now(),now(),now(),now()) on conflict(installation_id) do update set store_name=excluded.store_name,device_id=excluded.device_id,app_version_code=excluded.app_version_code,app_version_name=excluded.app_version_name,last_seen_at=now(),updated_at=now();
  return jsonb_build_object('status','complete','device_id',v_id);
 elsif p_action='confirm' then
  select * into v_pending from private.expiry_pending_store_switches where challenge_hash=p_challenge_hash and device_hash=p_device_hash and mobile_number=p_mobile_number and store_name=p_store_name and expires_at>now() for update;
  if not found then raise exception 'Switch confirmation expired. Please sign in again.'; end if;
  if v_pending.created_at>now()-interval '30 seconds' then raise exception 'Please wait for the 30-second confirmation period to finish.'; end if;
  select device_id into v_id from private.expiry_device_registry where device_hash=p_device_hash and store_name=p_store_name for update;
  if not found then
   insert into private.expiry_device_sequences(store_name,last_number) values(p_store_name,1) on conflict(store_name) do update set last_number=private.expiry_device_sequences.last_number+1 returning last_number into v_num;
   v_id:=upper(regexp_replace(trim(p_store_name),'[^A-Za-z0-9]+','-','g'))||'-'||lpad(v_num::text,3,'0');
   insert into private.expiry_device_registry(device_hash,store_name,device_id) values(p_device_hash,p_store_name,v_id);
  else update private.expiry_device_registry set last_seen_at=now() where device_hash=p_device_hash and store_name=p_store_name; end if;
  delete from private.store_sessions where device_hash=p_device_hash;
  insert into private.store_sessions(token_hash,mobile_number,expires_at,device_hash) values(p_token_hash,p_mobile_number,p_expires_at,p_device_hash);
  insert into public.app_installations(installation_id,store_name,device_id,app_version_code,app_version_name,platform,first_seen_at,last_seen_at,created_at,updated_at) values(p_installation_id,p_store_name,v_id,p_app_version_code,p_app_version_name,'android',now(),now(),now(),now()) on conflict(installation_id) do update set store_name=excluded.store_name,device_id=excluded.device_id,app_version_code=excluded.app_version_code,app_version_name=excluded.app_version_name,last_seen_at=now(),updated_at=now();
  delete from private.expiry_pending_store_switches where challenge_hash=p_challenge_hash;
  return jsonb_build_object('status','complete','device_id',v_id);
 elsif p_action='cancel' then delete from private.expiry_pending_store_switches where challenge_hash=p_challenge_hash and device_hash=p_device_hash; return jsonb_build_object('success',true);
 end if; raise exception 'Unsupported device access operation';
end; $$;
revoke all on function private.store_device_access(text,text,text,text,uuid,text,timestamptz,text,integer,text) from public,anon,authenticated;
grant execute on function private.store_device_access(text,text,text,text,uuid,text,timestamptz,text,integer,text) to service_role;
create or replace function public.store_device_access(p_action text,p_device_hash text,p_mobile_number text,p_store_name text,p_installation_id uuid,p_token_hash text,p_expires_at timestamptz,p_challenge_hash text,p_app_version_code integer default null,p_app_version_name text default null) returns jsonb language sql security invoker set search_path=pg_catalog,private,public as $$ select private.store_device_access(p_action,p_device_hash,p_mobile_number,p_store_name,p_installation_id,p_token_hash,p_expires_at,p_challenge_hash,p_app_version_code,p_app_version_name) $$;
revoke all on function public.store_device_access(text,text,text,text,uuid,text,timestamptz,text,integer,text) from public,anon,authenticated;
grant execute on function public.store_device_access(text,text,text,text,uuid,text,timestamptz,text,integer,text) to service_role;