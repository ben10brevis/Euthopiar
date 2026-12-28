-- Run this in your Supabase SQL Editor to host NavCode bundles on your Supabase server.
CREATE TABLE IF NOT EXISTS public.nav_codes (
    code TEXT PRIMARY KEY,
    label TEXT NOT NULL DEFAULT 'NavPlay Bundle',
    plugin_urls JSONB NOT NULL DEFAULT '[]'::jsonb,
    addon_urls JSONB NOT NULL DEFAULT '[]'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.nav_codes ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS "Allow public read of nav_codes" ON public.nav_codes;
CREATE POLICY "Allow public read of nav_codes"
    ON public.nav_codes
    FOR SELECT
    TO anon, authenticated
    USING (true);

INSERT INTO public.nav_codes (code, label, plugin_urls, addon_urls)
VALUES (
    '123456',
    'NavPlay Bundle 123456',
    '[
        "https://raw.githubusercontent.com/TheARCreactorGUY/Plugins/main/manifest.json",
        "https://raw.githubusercontent.com/yoruix/nuvio-providers/refs/heads/main/manifest.json",
        "https://raw.githubusercontent.com/Abinanthankv/NuvioRepo/refs/heads/master/manifest.json"
    ]'::jsonb,
    '[
        "https://hdhub.thevolecitor.qzz.io/eyJ0b3Jib3giOiJ1bnNldCIsInF1YWxpdGllcyI6IjIxNjBwLDEwODBwLDcyMHAiLCJzb3J0IjoiZGVzYyJ9/manifest.json",
        "https://pengu.uk/%7B%22auth_token%22%3A%22x3up3eO7El_E79gDO2fNvBN1LIz-jrKCwnrEhW2coJg%22%7D/manifest.json",
        "https://cncverse.dpdns.org/u/p_0w1h8kl2m1r1eu/manifest.json",
        "https://sports.highfly.to/configure",
        "https://hd.plavio.site/manifest.json"
    ]'::jsonb
)
ON CONFLICT (code) DO UPDATE SET
    label = EXCLUDED.label,
    plugin_urls = EXCLUDED.plugin_urls,
    addon_urls = EXCLUDED.addon_urls,
    updated_at = NOW();
