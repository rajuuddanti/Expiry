-- One app_installations row per physical Android device.
-- Android sends SHA-256(ANDROID_ID) as device_hash through the existing store-access flow.
-- Keep installation_id as the current app-installation token, but do not use it as device identity.

alter table public.app_installations
    add column if not exists device_hash text,
    add column if not exists version_updated_at timestamptz;

-- Backfill the stable device hash from the existing private registry.
-- The registry already maps the hashed Android ID to each store-specific device ID.
update public.app_installations ai
set device_hash = r.device_hash
from private.expiry_device_registry r
where ai.device_hash is null
  and ai.store_name = r.store_name
  and ai.device_id = r.device_id;

-- Retain the most recently seen row when older app installations created duplicates
-- for the same physical device. This affects only device-registration metadata.
with ranked as (
    select ctid,
           row_number() over (
               partition by device_hash
               order by last_seen_at desc nulls last, updated_at desc nulls last, created_at desc nulls last
           ) as rn
    from public.app_installations
    where device_hash is not null
)
delete from public.app_installations ai
using ranked r
where ai.ctid = r.ctid
  and r.rn > 1;

update public.app_installations
set version_updated_at = coalesce(updated_at, last_seen_at, created_at, now())
where version_updated_at is null;

create unique index if not exists app_installations_device_hash_uidx
    on public.app_installations(device_hash)
    where device_hash is not null;

create index if not exists app_installations_store_name_idx
    on public.app_installations(store_name);

-- Replace the registration RPC so repeat installs/logins/store switches update
-- the same physical-device row. Store-specific device IDs remain managed by
-- private.expiry_device_registry and are reused when switching back to a store.
create or replace function private.store_device_access(
    p_action text,
    p_device_hash text,
    p_mobile_number text,
    p_store_name text,
    p_installation_id uuid,
    p_token_hash text,
    p_expires_at timestamptz,
    p_challenge_hash text,
    p_app_version_code integer default null,
    p_app_version_name text default null
) returns jsonb
language plpgsql
security definer
set search_path = pg_catalog, private, public
as $$
declare
    v_existing record;
    v_id text;
    v_num bigint;
    v_pending record;
begin
    if p_action = 'register' then
        select store_name, device_id
        into v_existing
        from private.expiry_device_registry
        where device_hash = p_device_hash
          and store_name = p_store_name
        for update;

        if found then
            update private.expiry_device_registry
            set last_seen_at = now()
            where device_hash = p_device_hash and store_name = p_store_name;

            insert into private.store_sessions(token_hash, mobile_number, expires_at, device_hash)
            values (p_token_hash, p_mobile_number, p_expires_at, p_device_hash);

            insert into public.app_installations(
                installation_id, device_hash, store_name, device_id,
                app_version_code, app_version_name, platform,
                first_seen_at, last_seen_at, created_at, updated_at, version_updated_at
            )
            values (
                p_installation_id, p_device_hash, p_store_name, v_existing.device_id,
                p_app_version_code, p_app_version_name, 'android',
                now(), now(), now(), now(), now()
            )
            on conflict (device_hash) where device_hash is not null
            do update set
                installation_id = excluded.installation_id,
                store_name = excluded.store_name,
                device_id = excluded.device_id,
                version_updated_at = case
                    when public.app_installations.app_version_code is distinct from excluded.app_version_code
                      or public.app_installations.app_version_name is distinct from excluded.app_version_name
                    then now()
                    else public.app_installations.version_updated_at
                end,
                app_version_code = excluded.app_version_code,
                app_version_name = excluded.app_version_name,
                last_seen_at = now(),
                updated_at = now();

            return jsonb_build_object('status', 'complete', 'device_id', v_existing.device_id);
        end if;

        if exists (
            select 1 from private.expiry_device_registry
            where device_hash = p_device_hash
        ) then
            insert into private.expiry_pending_store_switches(
                challenge_hash, device_hash, mobile_number, store_name, installation_id, expires_at
            )
            values (
                p_challenge_hash, p_device_hash, p_mobile_number, p_store_name,
                p_installation_id, now() + interval '10 minutes'
            );

            select store_name, device_id
            into v_existing
            from private.expiry_device_registry
            where device_hash = p_device_hash
            order by created_at
            limit 1;

            return jsonb_build_object(
                'status', 'switch_required',
                'from_store', v_existing.store_name,
                'from_device_id', v_existing.device_id
            );
        end if;

        insert into private.expiry_device_sequences(store_name, last_number)
        values (p_store_name, 1)
        on conflict (store_name)
        do update set last_number = private.expiry_device_sequences.last_number + 1
        returning last_number into v_num;

        v_id := upper(regexp_replace(trim(p_store_name), '[^A-Za-z0-9 ]', '', 'g'))
                || '-' || lpad(v_num::text, 3, '0');

        insert into private.expiry_device_registry(device_hash, store_name, device_id)
        values (p_device_hash, p_store_name, v_id);

        insert into private.store_sessions(token_hash, mobile_number, expires_at, device_hash)
        values (p_token_hash, p_mobile_number, p_expires_at, p_device_hash);

        insert into public.app_installations(
            installation_id, device_hash, store_name, device_id,
            app_version_code, app_version_name, platform,
            first_seen_at, last_seen_at, created_at, updated_at, version_updated_at
        )
        values (
            p_installation_id, p_device_hash, p_store_name, v_id,
            p_app_version_code, p_app_version_name, 'android',
            now(), now(), now(), now(), now()
        )
        on conflict (device_hash) where device_hash is not null
        do update set
            installation_id = excluded.installation_id,
            store_name = excluded.store_name,
            device_id = excluded.device_id,
            version_updated_at = case
                when public.app_installations.app_version_code is distinct from excluded.app_version_code
                  or public.app_installations.app_version_name is distinct from excluded.app_version_name
                then now()
                else public.app_installations.version_updated_at
            end,
            app_version_code = excluded.app_version_code,
            app_version_name = excluded.app_version_name,
            last_seen_at = now(),
            updated_at = now();

        return jsonb_build_object('status', 'complete', 'device_id', v_id);

    elsif p_action = 'confirm' then
        select *
        into v_pending
        from private.expiry_pending_store_switches
        where challenge_hash = p_challenge_hash
          and device_hash = p_device_hash
          and mobile_number = p_mobile_number
          and store_name = p_store_name
          and expires_at > now()
        for update;

        if not found then
            raise exception 'Switch confirmation expired. Please sign in again.';
        end if;

        if v_pending.created_at > now() - interval '30 seconds' then
            raise exception 'Please wait for the 30-second confirmation period to finish.';
        end if;

        select device_id
        into v_id
        from private.expiry_device_registry
        where device_hash = p_device_hash and store_name = p_store_name
        for update;

        if not found then
            insert into private.expiry_device_sequences(store_name, last_number)
            values (p_store_name, 1)
            on conflict (store_name)
            do update set last_number = private.expiry_device_sequences.last_number + 1
            returning last_number into v_num;

            v_id := upper(regexp_replace(trim(p_store_name), '[^A-Za-z0-9 ]', '', 'g'))
                    || '-' || lpad(v_num::text, 3, '0');

            insert into private.expiry_device_registry(device_hash, store_name, device_id)
            values (p_device_hash, p_store_name, v_id);
        else
            update private.expiry_device_registry
            set last_seen_at = now()
            where device_hash = p_device_hash and store_name = p_store_name;
        end if;

        delete from private.store_sessions where device_hash = p_device_hash;

        insert into private.store_sessions(token_hash, mobile_number, expires_at, device_hash)
        values (p_token_hash, p_mobile_number, p_expires_at, p_device_hash);

        insert into public.app_installations(
            installation_id, device_hash, store_name, device_id,
            app_version_code, app_version_name, platform,
            first_seen_at, last_seen_at, created_at, updated_at, version_updated_at
        )
        values (
            p_installation_id, p_device_hash, p_store_name, v_id,
            p_app_version_code, p_app_version_name, 'android',
            now(), now(), now(), now(), now()
        )
        on conflict (device_hash) where device_hash is not null
        do update set
            installation_id = excluded.installation_id,
            store_name = excluded.store_name,
            device_id = excluded.device_id,
            version_updated_at = case
                when public.app_installations.app_version_code is distinct from excluded.app_version_code
                  or public.app_installations.app_version_name is distinct from excluded.app_version_name
                then now()
                else public.app_installations.version_updated_at
            end,
            app_version_code = excluded.app_version_code,
            app_version_name = excluded.app_version_name,
            last_seen_at = now(),
            updated_at = now();

        delete from private.expiry_pending_store_switches
        where challenge_hash = p_challenge_hash;

        return jsonb_build_object('status', 'complete', 'device_id', v_id);

    elsif p_action = 'cancel' then
        delete from private.expiry_pending_store_switches
        where challenge_hash = p_challenge_hash and device_hash = p_device_hash;
        return jsonb_build_object('success', true);

    elsif p_action = 'report-version' then
        -- This action is callable only by the trusted store-access Edge Function.
        -- It updates the existing device row and never allocates or changes a device ID.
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
            app_version_code = p_app_version_code,
            app_version_name = p_app_version_name,
            version_updated_at = case
                when app_version_code is distinct from p_app_version_code
                  or app_version_name is distinct from p_app_version_name
                then now()
                else version_updated_at
            end,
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
    end if;

    raise exception 'Unsupported device access operation';
end;
$$;

revoke all on function private.store_device_access(text, text, text, text, uuid, text, timestamptz, text, integer, text)
    from public, anon, authenticated;
grant execute on function private.store_device_access(text, text, text, text, uuid, text, timestamptz, text, integer, text)
    to service_role;

create or replace function public.store_device_access(
    p_action text,
    p_device_hash text,
    p_mobile_number text,
    p_store_name text,
    p_installation_id uuid,
    p_token_hash text,
    p_expires_at timestamptz,
    p_challenge_hash text,
    p_app_version_code integer default null,
    p_app_version_name text default null
) returns jsonb
language sql
security invoker
set search_path = pg_catalog, private, public
as $$
    select private.store_device_access(
        p_action, p_device_hash, p_mobile_number, p_store_name, p_installation_id,
        p_token_hash, p_expires_at, p_challenge_hash, p_app_version_code, p_app_version_name
    )
$$;

revoke all on function public.store_device_access(text, text, text, text, uuid, text, timestamptz, text, integer, text)
    from public, anon, authenticated;
grant execute on function public.store_device_access(text, text, text, text, uuid, text, timestamptz, text, integer, text)
    to service_role;

-- One row per physical device. The latest published release is compared by version_code,
-- never lexicographically by version_name.
create or replace view public.store_device_version_status as
with latest_release as (
    select version_code, version_name
    from public.app_releases
    where published_at is not null
    order by version_code desc, published_at desc
    limit 1
)
select
    ai.store_name as store,
    ai.device_id,
    lr.version_name as latest_app_version,
    coalesce(ai.app_version_code >= lr.version_code, false) as updated,
    ai.app_version_name as current_version,
    ai.version_updated_at as last_updated
from public.app_installations ai
left join latest_release lr on true
where ai.device_hash is not null;

comment on view public.store_device_version_status is
    'One current row per physical Android device, keyed internally by the SHA-256 Android ID hash. Updated compares installed and latest published version codes.';

revoke all on public.store_device_version_status from public, anon, authenticated;
grant select on public.store_device_version_status to service_role;
