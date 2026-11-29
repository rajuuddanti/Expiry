-- Silently report the installed app version using the already validated store session.
-- This migration is additive: it does not alter login, store switching, or device allocation.

create or replace function private.report_installed_version(
    p_device_hash text,
    p_store_name text,
    p_installation_id uuid,
    p_app_version_code integer,
    p_app_version_name text
) returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, private, public
as $$
declare
    v_id text;
begin
    if p_device_hash !~ '^[a-f0-9]{64}$'
       or p_store_name is null or btrim(p_store_name) = ''
       or p_installation_id is null
       or p_app_version_code is null or p_app_version_code < 1
       or p_app_version_name is null or btrim(p_app_version_name) = '' then
        raise exception 'Invalid installed app version details.';
    end if;

    select device_id
    into v_id
    from private.expiry_device_registry
    where device_hash = p_device_hash
      and store_name = p_store_name
    for update;

    if not found then
        raise exception 'Registered device/store assignment was not found.';
    end if;

    update public.app_installations
    set installation_id = p_installation_id,
        version_updated_at = case
            when app_version_code is distinct from p_app_version_code
              or app_version_name is distinct from p_app_version_name
            then now()
            else version_updated_at
        end,
        app_version_code = p_app_version_code,
        app_version_name = p_app_version_name,
        last_seen_at = now(),
        updated_at = now()
    where device_hash = p_device_hash
      and store_name = p_store_name;

    if not found then
        insert into public.app_installations(
            installation_id, device_hash, store_name, device_id,
            app_version_code, app_version_name, platform,
            first_seen_at, last_seen_at, created_at, updated_at, version_updated_at
        )
        values (
            p_installation_id, p_device_hash, p_store_name, v_id,
            p_app_version_code, p_app_version_name, 'android',
            now(), now(), now(), now(), now()
        );
    end if;

    return jsonb_build_object('status', 'updated', 'device_id', v_id);
end;
$$;

revoke all on function private.report_installed_version(text, text, uuid, integer, text)
    from public, anon, authenticated;
grant execute on function private.report_installed_version(text, text, uuid, integer, text)
    to service_role;

create or replace function public.report_installed_version(
    p_device_hash text,
    p_store_name text,
    p_installation_id uuid,
    p_app_version_code integer,
    p_app_version_name text
) returns jsonb
language sql
security invoker
set search_path = pg_catalog, private, public
as $$
    select private.report_installed_version(
        p_device_hash, p_store_name, p_installation_id,
        p_app_version_code, p_app_version_name
    )
$$;

revoke all on function public.report_installed_version(text, text, uuid, integer, text)
    from public, anon, authenticated;
grant execute on function public.report_installed_version(text, text, uuid, integer, text)
    to service_role;
