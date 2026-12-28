-- Run this in your Supabase SQL Editor to enable server-backed NavPlay Watch Party.

CREATE TABLE IF NOT EXISTS public.watch_parties (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code TEXT UNIQUE NOT NULL,
    host_member_id TEXT NOT NULL,
    host_only BOOLEAN NOT NULL DEFAULT FALSE,
    media JSONB NOT NULL,
    playback JSONB,
    stream JSONB,
    max_members INT NOT NULL DEFAULT 12,
    ended_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS public.watch_party_members (
    party_id UUID NOT NULL REFERENCES public.watch_parties(id) ON DELETE CASCADE,
    member_id TEXT NOT NULL,
    display_name TEXT NOT NULL,
    avatar_id TEXT NOT NULL DEFAULT 'default1',
    avatar_color TEXT,
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (party_id, member_id)
);

CREATE TABLE IF NOT EXISTS public.watch_party_messages (
    id TEXT PRIMARY KEY,
    party_id UUID NOT NULL REFERENCES public.watch_parties(id) ON DELETE CASCADE,
    member_id TEXT NOT NULL,
    display_name TEXT NOT NULL,
    avatar_id TEXT NOT NULL DEFAULT 'default1',
    avatar_color TEXT,
    body TEXT NOT NULL,
    sent_at_ms BIGINT NOT NULL
);

CREATE OR REPLACE FUNCTION public.watch_party_clock()
RETURNS BIGINT
LANGUAGE sql
STABLE
AS $$
    SELECT (EXTRACT(EPOCH FROM CLOCK_TIMESTAMP()) * 1000)::BIGINT;
$$;

CREATE OR REPLACE FUNCTION public._watch_party_snapshot(p_party_id UUID, p_member_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    v_party public.watch_parties%ROWTYPE;
    v_members JSONB;
BEGIN
    SELECT * INTO v_party FROM public.watch_parties WHERE id = p_party_id;
    IF NOT FOUND OR v_party.ended_at IS NOT NULL THEN
        RETURN jsonb_build_object('error', 'Room ended');
    END IF;

    SELECT COALESCE(jsonb_agg(jsonb_build_object(
        'id', m.member_id,
        'display_name', m.display_name,
        'avatar_id', m.avatar_id,
        'avatar_color', m.avatar_color
    ) ORDER BY m.last_seen_at DESC), '[]'::jsonb)
    INTO v_members
    FROM public.watch_party_members m
    WHERE m.party_id = p_party_id
      AND m.last_seen_at > NOW() - INTERVAL '90 seconds';

    RETURN jsonb_build_object(
        'party_id', v_party.id::TEXT,
        'code', v_party.code,
        'member_id', p_member_id,
        'host_member_id', v_party.host_member_id,
        'host_only', v_party.host_only,
        'media', v_party.media,
        'playback', v_party.playback,
        'stream', v_party.stream,
        'members', v_members,
        'max_members', v_party.max_members
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_create(
    p_device_id TEXT,
    p_display_name TEXT,
    p_avatar_id TEXT DEFAULT 'default1',
    p_avatar_color TEXT DEFAULT NULL,
    p_media JSONB DEFAULT '{}'::jsonb,
    p_playback JSONB DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    v_code TEXT;
    v_party_id UUID;
    v_attempt INT := 0;
BEGIN
    LOOP
        v_attempt := v_attempt + 1;
        v_code := (FLOOR(RANDOM() * 900) + 100)::INT::TEXT;
        EXIT WHEN NOT EXISTS (
            SELECT 1 FROM public.watch_parties WHERE code = v_code AND ended_at IS NULL
        ) OR v_attempt >= 30;
    END LOOP;
    IF EXISTS (SELECT 1 FROM public.watch_parties WHERE code = v_code AND ended_at IS NULL) THEN
        v_code := LPAD((FLOOR(RANDOM() * 1000))::INT::TEXT, 3, '0');
    END IF;
    INSERT INTO public.watch_parties (code, host_member_id, media, playback)
    VALUES (v_code, p_device_id, p_media, p_playback)
    RETURNING id INTO v_party_id;

    INSERT INTO public.watch_party_members (party_id, member_id, display_name, avatar_id, avatar_color)
    VALUES (v_party_id, p_device_id, p_display_name, p_avatar_id, p_avatar_color);

    RETURN public._watch_party_snapshot(v_party_id, p_device_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_join(
    p_code TEXT,
    p_device_id TEXT,
    p_display_name TEXT,
    p_avatar_id TEXT DEFAULT 'default1',
    p_avatar_color TEXT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    v_party public.watch_parties%ROWTYPE;
    v_count INT;
BEGIN
    SELECT * INTO v_party
    FROM public.watch_parties
    WHERE UPPER(code) = UPPER(TRIM(p_code)) AND ended_at IS NULL
    LIMIT 1;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('error', 'Room not found');
    END IF;

    SELECT COUNT(*) INTO v_count
    FROM public.watch_party_members
    WHERE party_id = v_party.id AND last_seen_at > NOW() - INTERVAL '90 seconds';

    IF v_count >= v_party.max_members THEN
        RETURN jsonb_build_object('error', 'Room full');
    END IF;

    INSERT INTO public.watch_party_members (party_id, member_id, display_name, avatar_id, avatar_color, last_seen_at)
    VALUES (v_party.id, p_device_id, p_display_name, p_avatar_id, p_avatar_color, NOW())
    ON CONFLICT (party_id, member_id) DO UPDATE SET
        display_name = EXCLUDED.display_name,
        avatar_id = EXCLUDED.avatar_id,
        avatar_color = EXCLUDED.avatar_color,
        last_seen_at = NOW();

    RETURN public._watch_party_snapshot(v_party.id, p_device_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_preview(p_code TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    v_party public.watch_parties%ROWTYPE;
    v_count INT;
BEGIN
    SELECT * INTO v_party
    FROM public.watch_parties
    WHERE UPPER(code) = UPPER(TRIM(p_code)) AND ended_at IS NULL
    LIMIT 1;

    IF NOT FOUND THEN
        RETURN jsonb_build_object('error', 'Room not found');
    END IF;

    SELECT COUNT(*) INTO v_count
    FROM public.watch_party_members
    WHERE party_id = v_party.id AND last_seen_at > NOW() - INTERVAL '90 seconds';

    RETURN jsonb_build_object(
        'party_id', v_party.id::TEXT,
        'code', v_party.code,
        'media', v_party.media,
        'members', v_count,
        'max_members', v_party.max_members
    );
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_heartbeat(p_party_id UUID, p_device_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
BEGIN
    UPDATE public.watch_party_members
    SET last_seen_at = NOW()
    WHERE party_id = p_party_id AND member_id = p_device_id;
    RETURN public._watch_party_snapshot(p_party_id, p_device_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_update(
    p_party_id UUID,
    p_device_id TEXT,
    p_media JSONB DEFAULT NULL,
    p_playback JSONB DEFAULT NULL,
    p_stream JSONB DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
BEGIN
    UPDATE public.watch_parties
    SET media = COALESCE(p_media, media),
        playback = COALESCE(p_playback, playback),
        stream = COALESCE(p_stream, stream),
        updated_at = NOW()
    WHERE id = p_party_id AND ended_at IS NULL;
    RETURN public._watch_party_snapshot(p_party_id, p_device_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_leave(p_party_id UUID, p_device_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
BEGIN
    DELETE FROM public.watch_party_members WHERE party_id = p_party_id AND member_id = p_device_id;
    RETURN jsonb_build_object('left', true);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_end(p_party_id UUID, p_device_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
BEGIN
    UPDATE public.watch_parties SET ended_at = NOW() WHERE id = p_party_id AND host_member_id = p_device_id;
    RETURN jsonb_build_object('ended', true);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_set_host_only(p_party_id UUID, p_device_id TEXT, p_host_only BOOLEAN)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
BEGIN
    UPDATE public.watch_parties SET host_only = p_host_only WHERE id = p_party_id AND host_member_id = p_device_id;
    RETURN public._watch_party_snapshot(p_party_id, p_device_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_remove_member(p_party_id UUID, p_device_id TEXT, p_member_id TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
BEGIN
    DELETE FROM public.watch_party_members
    WHERE party_id = p_party_id AND member_id = p_member_id
      AND EXISTS (SELECT 1 FROM public.watch_parties WHERE id = p_party_id AND host_member_id = p_device_id);
    RETURN public._watch_party_snapshot(p_party_id, p_device_id);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_send_message(
    p_party_id UUID,
    p_device_id TEXT,
    p_body TEXT,
    p_client_id TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    v_member public.watch_party_members%ROWTYPE;
    v_now BIGINT;
BEGIN
    SELECT * INTO v_member FROM public.watch_party_members WHERE party_id = p_party_id AND member_id = p_device_id;
    v_now := public.watch_party_clock();
    INSERT INTO public.watch_party_messages (id, party_id, member_id, display_name, avatar_id, avatar_color, body, sent_at_ms)
    VALUES (p_client_id, p_party_id, p_device_id, COALESCE(v_member.display_name, 'Guest'), COALESCE(v_member.avatar_id, 'default1'), v_member.avatar_color, p_body, v_now)
    ON CONFLICT (id) DO NOTHING;
    RETURN jsonb_build_object('ok', true);
END;
$$;

CREATE OR REPLACE FUNCTION public.watch_party_list_messages(
    p_party_id UUID,
    p_device_id TEXT,
    p_after BIGINT DEFAULT NULL
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
AS $$
DECLARE
    v_messages JSONB;
BEGIN
    SELECT COALESCE(jsonb_agg(jsonb_build_object(
        'id', id,
        'member_id', member_id,
        'display_name', display_name,
        'avatar_id', avatar_id,
        'avatar_color', avatar_color,
        'body', body,
        'sent_at_ms', sent_at_ms
    ) ORDER BY sent_at_ms ASC), '[]'::jsonb)
    INTO v_messages
    FROM public.watch_party_messages
    WHERE party_id = p_party_id AND (p_after IS NULL OR sent_at_ms > p_after);
    RETURN jsonb_build_object('messages', v_messages);
END;
$$;
