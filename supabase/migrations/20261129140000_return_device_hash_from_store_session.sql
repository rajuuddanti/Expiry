-- Return the device identity bound to the authenticated opaque store session.
-- Required by the report-version action; does not change login/session behavior.
create or replace function public.store_private_access(
  p_action text,
  p_mobile_number text,
  p_token_hash text default null,
  p_expires_at timestamp with time zone default null,
  p_sync_id uuid default null,
  p_started_at timestamp with time zone default null,
  p_last_successful_sync_at timestamp with time zone default null
)
returns jsonb
language plpgsql
security definer
set search_path to 'pg_catalog', 'private', 'public'
as $function$
declare
  v_row record;
  v_updated integer;
begin
  if p_action = 'create_session' then
    insert into private.store_sessions(token_hash, mobile_number, expires_at)
    values (p_token_hash, p_mobile_number, p_expires_at);
    return jsonb_build_object('success', true);

  elsif p_action = 'get_session' then
    select mobile_number, expires_at, device_hash into v_row
    from private.store_sessions
    where token_hash = p_token_hash;
    if not found then return null; end if;
    return jsonb_build_object(
      'mobile_number', v_row.mobile_number,
      'expires_at', v_row.expires_at,
      'device_hash', v_row.device_hash
    );

  elsif p_action = 'archive_get' then
    select last_successful_sync_at, active_sync_id, active_sync_started_at
      into v_row
    from private.store_archive_sync_state
    where mobile_number = p_mobile_number;
    if not found then return null; end if;
    return jsonb_build_object(
      'last_successful_sync_at', v_row.last_successful_sync_at,
      'active_sync_id', v_row.active_sync_id,
      'active_sync_started_at', v_row.active_sync_started_at
    );

  elsif p_action = 'archive_begin' then
    insert into private.store_archive_sync_state(
      mobile_number, active_sync_id, active_sync_started_at
    ) values (p_mobile_number, p_sync_id, p_started_at)
    on conflict (mobile_number) do update set
      active_sync_id = excluded.active_sync_id,
      active_sync_started_at = excluded.active_sync_started_at;
    return jsonb_build_object('success', true);

  elsif p_action = 'archive_complete' then
    update private.store_archive_sync_state
    set last_successful_sync_at = p_last_successful_sync_at,
        active_sync_id = null,
        active_sync_started_at = null
    where mobile_number = p_mobile_number
      and active_sync_id = p_sync_id;
    get diagnostics v_updated = row_count;
    return jsonb_build_object('updated', v_updated = 1);

  elsif p_action = 'archive_cancel' then
    update private.store_archive_sync_state
    set active_sync_id = null,
        active_sync_started_at = null
    where mobile_number = p_mobile_number
      and active_sync_id = p_sync_id;
    get diagnostics v_updated = row_count;
    return jsonb_build_object('updated', v_updated = 1);
  end if;

  raise exception 'Unsupported private operation';
end;
$function$;
