CREATE TABLE virkailija_handoff_tokens
(
  token         text PRIMARY KEY,
  session_key   text        NOT NULL,
  virkailija_oid text       NOT NULL REFERENCES virkailija (oid),
  purpose       text        NOT NULL,
  target        text        NOT NULL,
  binding_hash  text        NOT NULL,
  valid         tstzrange   NOT NULL DEFAULT tstzrange(now(), now() + interval '30 seconds', '[)'),
  used_at       timestamptz
);

COMMENT ON TABLE virkailija_handoff_tokens IS 'Kertakäyttöiset tunnisteet, joilla virkailijan istunto siirretään hakemuspalvelun puolelle';
COMMENT ON COLUMN virkailija_handoff_tokens.session_key IS 'Virkailijan istunnon avain (sessions.key)';
COMMENT ON COLUMN virkailija_handoff_tokens.purpose IS 'Käyttötarkoitus: modify, rewrite, create-haku tai create-form';
COMMENT ON COLUMN virkailija_handoff_tokens.target IS 'Hakemuksen avain, haun oid tai lomakkeen avain käyttötarkoituksen mukaan';
COMMENT ON COLUMN virkailija_handoff_tokens.binding_hash IS 'Selaimeen asetetun sidontaevästeen SHA-256-tiiviste; tunniste kelpaa vain samassa selaimessa';
COMMENT ON COLUMN virkailija_handoff_tokens.used_at IS 'Tunnisteen käyttöaika; tunnisteen voi käyttää vain kerran';

CREATE TABLE hakija_virkailija_sessions
(
  key_hash       text PRIMARY KEY,
  session_key    text        NOT NULL,
  virkailija_ticket text     NOT NULL,
  virkailija_oid text        NOT NULL REFERENCES virkailija (oid),
  user_agent     text        NOT NULL,
  purpose        text        NOT NULL,
  target         text        NOT NULL,
  created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX hakija_virkailija_sessions_created_at_idx ON hakija_virkailija_sessions (created_at);

COMMENT ON TABLE hakija_virkailija_sessions IS 'Virkailijan istunnot hakemuspalvelun puolella; voimassa vain niin kauan kuin virkailijan oma istunto on voimassa';
COMMENT ON COLUMN hakija_virkailija_sessions.key_hash IS 'Hakemuspalvelun istuntoavaimen (evästeen arvo) SHA-256-tiiviste; avainta itseään ei tallenneta';
COMMENT ON COLUMN hakija_virkailija_sessions.user_agent IS 'Selaimen tunniste siirtohetkellä; istunto kelpaa vain samassa selaimessa';
COMMENT ON COLUMN hakija_virkailija_sessions.purpose IS 'Siirron käyttötarkoitus; istunto kelpaa vain siihen';
COMMENT ON COLUMN hakija_virkailija_sessions.target IS 'Siirron kohde (hakemuksen avain, haun oid tai lomakkeen avain); istunto kelpaa vain siihen';
COMMENT ON COLUMN hakija_virkailija_sessions.session_key IS 'Virkailijan istunnon avain (sessions.key), josta oikeudet tarkistetaan jokaisessa pyynnössä';
COMMENT ON COLUMN hakija_virkailija_sessions.virkailija_ticket IS 'Virkailijan kirjautumisen CAS-tiketti; uusi kirjautuminen samalla istuntoavaimella ei herätä vanhaa istuntoa';
