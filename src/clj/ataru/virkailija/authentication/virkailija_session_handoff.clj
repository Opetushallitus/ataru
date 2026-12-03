(ns ataru.virkailija.authentication.virkailija-session-handoff
  "Virkailijan istunnon siirto virkailijan sovelluksesta hakemuspalveluun ilman salaisuuslinkkiä.

   1. Hakemuspalvelu asettaa selaimeen satunnaisen sidontaevästeen ja ohjaa virkailijan sovellukseen
      evästeen tiivisteen kanssa.
   2. Virkailijan sovellus tarkistaa istunnon ja oikeudet ja luo kertakäyttöisen, hetken voimassa olevan
      siirtotunnisteen, joka on sidottu virkailijan istuntoon, käyttötarkoitukseen ja tiivisteeseen.
   3. Hakemuspalvelu lunastaa tunnisteen vain, jos samasta selaimesta tulee tiivistettä vastaava
      sidontaeväste, ja luo oman istuntonsa. Vuotanut tunniste ei siten kelpaa toisessa selaimessa.

   Hakemuspalvelun istunto viittaa virkailijan omaan istuntoon, josta oikeudet luetaan jokaisessa
   pyynnössä. Uloskirjautuminen tai istunnon vanheneminen päättää siten myös hakemuspalvelun istunnon.
   Istunto kelpaa vain siirron käyttötarkoitukseen ja kohteeseen (esim. yhteen hakemukseen) ja samassa
   selaimessa, ja tietokantaan tallennetaan vain istuntoavaimen tiiviste."
  (:require [ataru.applications.application-access-control :as aac]
            [ataru.db.db :as db]
            [cheshire.core :as json]
            [ataru.util.random :as crypto]
            [clj-ring-db-session.session.session-store :as session-store]
            [clojure.java.jdbc :as jdbc]
            [clojure.string :as string]))

(def purposes #{"modify" "rewrite" "create-haku" "create-form"})

;; Hakemuspalvelun istunto on voimassa enintään tämän ajan (tunteina), vaikka virkailijan istunto jatkuisi.
(def max-session-age-hours 12)

(defn authorized?
  "Tarkistaa virkailijan oikeuden käyttötarkoitukseen. Hakemuksen muokkaus vaatii muokkausoikeuden ja
   uudelleenkirjoitus lisäksi pääkäyttäjyyden. Testihakemuksen täyttöön riittää kirjautuminen, kuten
   salaisuuksiin perustuvassa mallissa."
  [organization-service tarjonta-service suoritus-service session purpose target]
  (case purpose
    "modify"  (boolean (aac/application-edit-authorized?
                         organization-service tarjonta-service suoritus-service session target))
    "rewrite" (and (boolean (aac/applications-access-authorized?
                              organization-service tarjonta-service session [target] [:edit-applications]))
                   (boolean (-> session :identity :superuser)))
    ("create-haku" "create-form") true
    false))

(defn edit-organizations-json
  "Virkailijan hakemusten muokkausoikeuden organisaatiot hakemuksen tapahtumaa varten."
  [session]
  (->> (-> session :identity :user-right-organizations :edit-applications)
       (map :oid)
       (json/generate-string)))

(defn new-binding-value []
  (crypto/url-part 32))

(defn binding-hash
  "Sidontaevästeen arvon SHA-256-tiiviste heksadesimaaleina."
  [value]
  (crypto/sha256-hex value))

(defn- datasource []
  {:datasource (db/get-datasource :db)})

(defn create-handoff-token!
  "Luo kertakäyttöisen siirtotunnisteen virkailijan istunnolle. Vanhentuneet tunnisteet siivotaan samalla."
  [session purpose target binding-hash]
  {:pre [(contains? purposes purpose)
         (not (string/blank? target))
         (not (string/blank? binding-hash))
         (some? (:key session))
         (some? (get-in session [:identity :oid]))]}
  (let [token (crypto/url-part 32)]
    (jdbc/with-db-transaction [conn (datasource)]
      (jdbc/execute! conn ["DELETE FROM virkailija_handoff_tokens WHERE upper(valid) < now() - interval '1 day'"])
      (jdbc/execute! conn ["INSERT INTO virkailija_handoff_tokens
                            (token, session_key, virkailija_oid, purpose, target, binding_hash)
                            VALUES (?, ?, ?, ?, ?, ?)"
                           token
                           (:key session)
                           (get-in session [:identity :oid])
                           purpose
                           target
                           binding-hash]))
    token))

(defn consume-handoff-token!
  "Lunastaa voimassa olevan, käyttämättömän tunnisteen. Palauttaa tunnisteen tiedot tai nil."
  [token]
  (when-not (string/blank? token)
    (jdbc/with-db-transaction [conn (datasource)]
      (first (jdbc/query conn ["UPDATE virkailija_handoff_tokens
                                SET used_at = now()
                                WHERE token = ? AND used_at IS NULL AND valid @> now()
                                RETURNING session_key, virkailija_oid, purpose, target, binding_hash"
                               token])))))

(defn- session-store []
  (session-store/create-session-store (db/get-datasource :db)))

(defn- idle-expired?
  "Onko virkailijan istunto vanhentunut käyttämättömyyden vuoksi. Jos vanhenemisaikaa ei löydy (esim.
   kirjaston tallentama avain muuttuu), istuntoa pidetään vanhentuneena, jottei se jää voimaan rajatta."
  [session]
  (let [end-time (:ring.middleware.session-timeout/idle-timeout session)]
    (or (not (number? end-time))
        (< end-time (quot (System/currentTimeMillis) 1000)))))

(defn read-virkailija-session
  "Virkailijan oma istunto, jos se on yhä kirjautunut eikä vanhentunut."
  [session-key]
  (when-not (string/blank? session-key)
    (let [session (session-store/read-data (session-store) session-key)]
      (when (and (true? (:logged-in session))
                 (some? (get-in session [:identity :oid]))
                 (not (idle-expired? session)))
        session))))

(defn create-hakija-session!
  "Luo hakemuspalvelun istunnon, joka viittaa virkailijan istuntoon ja sen kirjautumisen CAS-tikettiin ja
   kelpaa vain annettuun käyttötarkoitukseen ja kohteeseen samassa selaimessa. Tietokantaan tallennetaan
   vain avaimen tiiviste. Vanhat istunnot siivotaan samalla."
  [virkailija-session user-agent purpose target]
  {:pre [(some? (:key virkailija-session))
         (some? (get-in virkailija-session [:identity :ticket]))
         (some? (get-in virkailija-session [:identity :oid]))
         (not (string/blank? user-agent))
         (contains? purposes purpose)
         (not (string/blank? target))]}
  (let [key (crypto/url-part 32)]
    (jdbc/with-db-transaction [conn (datasource)]
      (jdbc/execute! conn ["DELETE FROM hakija_virkailija_sessions WHERE created_at < now() - make_interval(hours => ?::int)"
                           max-session-age-hours])
      (jdbc/execute! conn ["INSERT INTO hakija_virkailija_sessions
                            (key_hash, session_key, virkailija_ticket, virkailija_oid, user_agent, purpose, target)
                            VALUES (?, ?, ?, ?, ?, ?, ?)"
                           (crypto/sha256-hex key)
                           (:key virkailija-session)
                           (get-in virkailija-session [:identity :ticket])
                           (get-in virkailija-session [:identity :oid])
                           user-agent
                           purpose
                           target]))
    key))

(defn virkailija-session-for-hakija-session
  "Hakemuspalvelun istuntoavainta vastaava virkailijan istunto, jos molemmat ovat voimassa, pyyntö tulee
   samasta selaimesta, istunnon käyttötarkoitus on jokin sallituista ja kohde on sama, ja virkailijan istunto
   on yhä sama kirjautuminen (sama CAS-tiketti). Uloskirjautuminen ja uusi kirjautuminen samassa selaimessa
   käyttää samaa istuntoavainta, mutta tiketti vaihtuu."
  [hakija-session-key user-agent allowed-purposes target]
  (when-not (or (string/blank? hakija-session-key)
                (string/blank? user-agent)
                (string/blank? target)
                (empty? allowed-purposes))
    (when-let [{:keys [session_key virkailija_oid virkailija_ticket]}
               (first (jdbc/query (datasource)
                                  (into
                                    [(str "SELECT session_key, virkailija_oid, virkailija_ticket
                                           FROM hakija_virkailija_sessions
                                           WHERE key_hash = ? AND
                                                 created_at > now() - make_interval(hours => ?::int) AND
                                                 user_agent = ? AND
                                                 target = ? AND
                                                 purpose IN (" (string/join ", " (repeat (count allowed-purposes) "?")) ")")
                                     (crypto/sha256-hex hakija-session-key)
                                     max-session-age-hours
                                     user-agent
                                     target]
                                    allowed-purposes)))]
      (when-let [session (read-virkailija-session session_key)]
        (when (and (= virkailija_oid (get-in session [:identity :oid]))
                   (= virkailija_ticket (get-in session [:identity :ticket])))
          session)))))
