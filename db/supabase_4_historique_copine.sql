-- Coach Sportif — étape 4 : historique séparé de ta copine (à coller en entier dans Supabase > SQL Editor > Run)

-- 0006 : historique de la partenaire d'entraînement (mode duo).
-- Ses séries sont rangées à part : elles ne se mélangent jamais avec celles de l'utilisateur
-- (ni dans completed_sets, ni dans les références, ni dans la progression).

create table if not exists partner_sets (
  id                bigint generated always as identity primary key,
  user_id           uuid not null default auth.uid(),
  partner_label     text not null default 'Copine' check (length(partner_label) between 1 and 40),
  activity_date     date not null,
  session_key       text,                 -- séance prévue correspondante (ou null)
  variant_key       text not null,        -- même identifiant de machine/variante que l'utilisateur
  exercise_name     text,
  exercise_position int,
  set_index         int not null check (set_index >= 1),
  is_warmup         boolean not null default false,
  load_kg           numeric(6,2) check (load_kg is null or load_kg >= 0),
  reps              int check (reps is null or reps >= 0),
  steps             int check (steps is null or steps >= 0),
  seconds           int check (seconds is null or seconds >= 0),
  notes             text,
  source            provenance not null default 'app_logged',
  created_at        timestamptz not null default now(),
  check (reps is not null or steps is not null or seconds is not null)
);
create index if not exists partner_sets_lookup on partner_sets(user_id, partner_label, variant_key, activity_date desc);
create index if not exists partner_sets_session on partner_sets(user_id, partner_label, activity_date, session_key);

alter table partner_sets enable row level security;
alter table partner_sets force row level security;
drop policy if exists owner_all on partner_sets;
create policy owner_all on partner_sets for all to public using (user_id = auth.uid()) with check (user_id = auth.uid());
revoke all on partner_sets from anon, public;
grant select on partner_sets to authenticated;

-- Enregistre (ou remplace) les séries de la partenaire pour une séance donnée.
-- p_sets : [{variant_key, exercise_name?, exercise_position?, set_index, is_warmup?, load_kg?, reps?, steps?, seconds?, notes?}]
create or replace function save_partner_sets(p_date date, p_session_key text, p_label text, p_sets jsonb,
  p_idempotency_key text default null, p_actor text default 'android_app', p_source text default 'app_logged') returns jsonb
language plpgsql volatile security definer set search_path = public, pg_temp as $$
declare u uuid := coach_private.uid();
        lbl text := coalesce(nullif(trim(p_label), ''), 'Copine');
        req jsonb := jsonb_build_object('d', p_date, 'k', p_session_key, 'l', lbl, 's', p_sets, 'src', p_source);
        prev jsonb; s jsonb; n int := 0; removed int; res jsonb;
begin
  prev := coach_private.idem_lookup(u, p_idempotency_key, 'save_partner_sets', req);
  if prev is not null then return prev; end if;
  if p_date is null then perform coach_private.fail(400, 'date_required', '{}'::jsonb); end if;
  if p_sets is null or jsonb_typeof(p_sets) <> 'array' then
    perform coach_private.fail(400, 'sets_array_required', '{}'::jsonb);
  end if;
  if p_source not in ('app_logged', 'user_report') then
    perform coach_private.fail(400, 'invalid_source', jsonb_build_object('allowed', jsonb_build_array('app_logged', 'user_report')));
  end if;

  delete from partner_sets where user_id = u and partner_label = lbl and activity_date = p_date
     and session_key is not distinct from p_session_key;
  get diagnostics removed = row_count;

  for s in select * from jsonb_array_elements(p_sets) loop
    if coalesce(s->>'variant_key', '') = '' then
      perform coach_private.fail(400, 'variant_key_required', jsonb_build_object('set', s));
    end if;
    if s->>'reps' is null and s->>'steps' is null and s->>'seconds' is null then
      perform coach_private.fail(400, 'performance_required', jsonb_build_object('set', s));
    end if;
    insert into partner_sets(user_id, partner_label, activity_date, session_key, variant_key, exercise_name,
      exercise_position, set_index, is_warmup, load_kg, reps, steps, seconds, notes, source)
    values (u, lbl, p_date, p_session_key, s->>'variant_key', s->>'exercise_name',
      (s->>'exercise_position')::int, coalesce((s->>'set_index')::int, n + 1), coalesce((s->>'is_warmup')::boolean, false),
      (s->>'load_kg')::numeric, (s->>'reps')::int, (s->>'steps')::int, (s->>'seconds')::int, s->>'notes',
      p_source::provenance);
    n := n + 1;
  end loop;

  res := jsonb_build_object('success', true, 'partner_label', lbl, 'date', p_date, 'session_key', p_session_key,
                            'sets_saved', n, 'sets_replaced', removed);
  return coach_private.idem_store(u, p_idempotency_key, 'save_partner_sets', req, res);
end $$;

-- Historique de la partenaire sur UNE variante, même forme que get_exercise_history.
create or replace function get_partner_history(p_variant_key text, p_label text default 'Copine', p_limit int default 10)
returns jsonb
language plpgsql stable security definer set search_path = public, pg_temp as $$
declare u uuid := coach_private.uid(); v exercise_variants;
        lbl text := coalesce(nullif(trim(p_label), ''), 'Copine'); sessions jsonb;
begin
  select * into v from exercise_variants where user_id = u and key = p_variant_key;
  select coalesce(jsonb_agg(x order by (x->>'date') desc), '[]') into sessions from (
    select jsonb_strip_nulls(jsonb_build_object(
             'date', g.activity_date,
             'completed_activity_id', 'partner-' || g.activity_date || '-' || coalesce(g.session_key, ''),
             'planned_session_key', g.session_key,
             'source', min(g.source::text),
             'work_sets', (select jsonb_agg(jsonb_strip_nulls(jsonb_build_object('set_index', p.set_index,
                              'load_kg', p.load_kg, 'load_basis', v.load_basis, 'reps', p.reps, 'steps', p.steps,
                              'seconds', p.seconds, 'notes', p.notes)) order by p.set_index)
                           from partner_sets p where p.user_id = u and p.partner_label = lbl and p.variant_key = p_variant_key
                             and p.activity_date = g.activity_date and p.session_key is not distinct from g.session_key
                             and not p.is_warmup),
             'warmup_sets_count', nullif(count(*) filter (where g.is_warmup), 0))) as x
    from partner_sets g
    where g.user_id = u and g.partner_label = lbl and g.variant_key = p_variant_key
    group by g.activity_date, g.session_key
    order by g.activity_date desc
    limit greatest(1, least(coalesce(p_limit, 10), 100))
  ) t;
  return jsonb_build_object(
    'partner_label', lbl,
    'variant', case when v.id is not null then coach_private.variant_json(u, v)
                    else jsonb_build_object('variant_key', p_variant_key, 'name', p_variant_key) end,
    'reference', jsonb_build_object('last_logged', (
        select jsonb_build_object('date', x->>'date', 'sets', x->'work_sets', 'source', x->>'source',
                                  'completed_activity_id', x->>'completed_activity_id')
        from jsonb_array_elements(sessions) x where x ? 'work_sets' limit 1)),
    'sessions', sessions);
end $$;

-- Variantes déjà travaillées par la partenaire (pour la bascule Moi / Copine de l'onglet Progrès).
create or replace function list_partner_variants(p_label text default 'Copine') returns jsonb
language sql stable security definer set search_path = public, pg_temp as $$
  select coalesce(jsonb_agg(jsonb_build_object('variant_key', variant_key, 'name', name, 'last_date', last_date)
                            order by last_date desc), '[]')
  from (select p.variant_key, coalesce(max(v.name), max(p.exercise_name), p.variant_key) as name, max(p.activity_date) as last_date
        from partner_sets p left join exercise_variants v on v.user_id = p.user_id and v.key = p.variant_key
        where p.user_id = coach_private.uid() and p.partner_label = coalesce(nullif(trim(p_label), ''), 'Copine')
        group by p.variant_key) t
$$;

revoke execute on function save_partner_sets(date, text, text, jsonb, text, text, text),
  get_partner_history(text, text, int), list_partner_variants(text) from public, anon;
grant execute on function save_partner_sets(date, text, text, jsonb, text, text, text),
  get_partner_history(text, text, int), list_partner_variants(text) to authenticated;

-- Export / suppression RGPD : incluent désormais l'historique de la partenaire.
create or replace function export_my_data() returns jsonb
language plpgsql stable security definer set search_path = public, pg_temp as $$
declare u uuid := coach_private.uid(); res jsonb := jsonb_build_object('exported_at', now(), 'format_version', 1); t text; r jsonb;
begin
  foreach t in array array['athlete_profiles','goals','events','exercise_variants','exercise_references','training_plans',
      'planned_activities','exercise_targets','completed_activities','completed_sets','endurance_metrics','benchmarks',
      'wellness_checks','device_metrics','change_log','partner_sets'] loop
    execute format('select coalesce(jsonb_agg(to_jsonb(x) - ''user_id''), ''[]'') from %I x where x.user_id = $1', t) using u into r;
    res := res || jsonb_build_object(t, r);
  end loop;
  return res;
end $$;

-- Supprime toutes les données sportives de l'utilisateur. La suppression du compte d'authentification
-- elle-même se fait côté Supabase Auth (voir docs/DEPLOIEMENT.md) ; ON DELETE CASCADE couvre alors le reste.
create or replace function delete_my_data(p_confirmation text) returns jsonb
language plpgsql volatile security definer set search_path = public, pg_temp as $$
declare u uuid := coach_private.uid(); t text; n bigint; total bigint := 0;
begin
  if p_confirmation is distinct from 'SUPPRIMER TOUTES MES DONNEES' then
    perform coach_private.fail(422, 'confirmation_required', jsonb_build_object('expected', 'SUPPRIMER TOUTES MES DONNEES'));
  end if;
  foreach t in array array['sync_operations','change_log','partner_sets','wellness_checks','completed_sets','endurance_metrics',
      'completed_activities','exercise_targets','planned_activities','training_plans','exercise_references','exercise_variants',
      'benchmarks','device_metrics','events','goals','athlete_profiles'] loop
    execute format('delete from %I where user_id = $1', t) using u;
    get diagnostics n = row_count; total := total + n;
  end loop;
  return jsonb_build_object('success', true, 'rows_deleted', total);
end $$;


-- ---------------------------------------------------------------- reprise de la séance du 30/11 (valeurs saisies en mode duo)
select set_config('request.jwt.claims', json_build_object('sub', (select id from auth.users limit 1), 'role', 'authenticated')::text, false);
select save_partner_sets('2026-11-30', '20261130_upper', 'Copine', '[
  {"variant_key":"developpe_machine_unspecified","exercise_name":"Développé machine","exercise_position":1,"set_index":1,"is_warmup":true,"load_kg":20,"reps":10},
  {"variant_key":"developpe_machine_unspecified","exercise_name":"Développé machine","exercise_position":1,"set_index":1,"load_kg":50,"reps":10},
  {"variant_key":"developpe_machine_unspecified","exercise_name":"Développé machine","exercise_position":1,"set_index":2,"load_kg":50,"reps":10},
  {"variant_key":"developpe_machine_unspecified","exercise_name":"Développé machine","exercise_position":1,"set_index":3,"load_kg":50,"reps":10},
  {"variant_key":"pullups_bodyweight","exercise_name":"Tractions","exercise_position":2,"set_index":1,"reps":3},
  {"variant_key":"pullups_bodyweight","exercise_name":"Tractions","exercise_position":2,"set_index":2,"reps":3},
  {"variant_key":"vertical_row_machine_120","exercise_name":"Tirage vertical","exercise_position":3,"set_index":1,"load_kg":40,"reps":10},
  {"variant_key":"vertical_row_machine_120","exercise_name":"Tirage vertical","exercise_position":3,"set_index":2,"load_kg":100,"reps":10},
  {"variant_key":"vertical_row_machine_120","exercise_name":"Tirage vertical","exercise_position":3,"set_index":3,"load_kg":100,"reps":10},
  {"variant_key":"vertical_row_machine_120","exercise_name":"Tirage vertical","exercise_position":3,"set_index":4,"load_kg":100,"reps":10},
  {"variant_key":"horizontal_row","exercise_name":"Tirage horizontal","exercise_position":4,"set_index":1,"load_kg":66,"reps":10},
  {"variant_key":"horizontal_row","exercise_name":"Tirage horizontal","exercise_position":4,"set_index":2,"load_kg":66,"reps":10},
  {"variant_key":"horizontal_row","exercise_name":"Tirage horizontal","exercise_position":4,"set_index":3,"load_kg":66,"reps":10},
  {"variant_key":"rear_delt","exercise_name":"Rear Delt","exercise_position":5,"set_index":1,"load_kg":39,"reps":10},
  {"variant_key":"rear_delt","exercise_name":"Rear Delt","exercise_position":5,"set_index":2,"load_kg":45,"reps":10},
  {"variant_key":"rear_delt","exercise_name":"Rear Delt","exercise_position":5,"set_index":3,"load_kg":45,"reps":10},
  {"variant_key":"lateral_raise","exercise_name":"Élévations latérales","exercise_position":6,"set_index":1,"load_kg":4.5,"reps":10},
  {"variant_key":"lateral_raise","exercise_name":"Élévations latérales","exercise_position":6,"set_index":2,"load_kg":4.5,"reps":10},
  {"variant_key":"lateral_raise","exercise_name":"Élévations latérales","exercise_position":6,"set_index":3,"load_kg":4.5,"reps":10},
  {"variant_key":"triceps_high_cable","exercise_name":"Triceps poulie haute","exercise_position":7,"set_index":1,"load_kg":13.5,"reps":10},
  {"variant_key":"triceps_high_cable","exercise_name":"Triceps poulie haute","exercise_position":7,"set_index":2,"load_kg":13.5,"reps":10},
  {"variant_key":"triceps_high_cable","exercise_name":"Triceps poulie haute","exercise_position":7,"set_index":3,"load_kg":15.8,"reps":10},
  {"variant_key":"triceps_high_cable","exercise_name":"Triceps poulie haute","exercise_position":7,"set_index":4,"load_kg":15.8,"reps":10},
  {"variant_key":"dumbbell_curl","exercise_name":"Curl haltères","exercise_position":8,"set_index":1,"load_kg":9,"reps":10},
  {"variant_key":"dumbbell_curl","exercise_name":"Curl haltères","exercise_position":8,"set_index":2,"load_kg":9,"reps":10},
  {"variant_key":"dumbbell_curl","exercise_name":"Curl haltères","exercise_position":8,"set_index":3,"load_kg":9,"reps":10}
]'::jsonb, 'reprise-copine-2026-11-30', 'sql_editor', 'user_report');

-- Vérification : doit afficher 26 lignes au total (dont 1 échauffement)
select count(*) as series_copine, count(*) filter (where is_warmup) as echauffements from partner_sets;
