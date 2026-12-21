(ns ataru.cas-oppija.cas-oppija-session-store
  "Oppijan CAS-oppija-istunnot. Istunnon avain on kirjautumistunniste (evästeen arvo), joten
   tietokantaan tallennetaan vain sen SHA-256-tiiviste, eikä avainta kirjata lokiin. Istunto on
   sidottu selaimeen: kirjautumisen selaimen tunniste (User-Agent) tallennetaan, ja istunto kelpaa
   vain samalla tunnisteella."
  (:require
    [ataru.db.db :refer [exec exec-conn]]
    [ataru.util.random :as crypto]
    [taoensso.timbre :as log]
    [yesql.core :refer [defqueries]]))

(defqueries "sql/oppija-session-queries.sql")

(declare yesql-add-oppija-session-query!)
(declare yesql-read-oppija-session-query)
(declare yesql-delete-oppija-session-by-ticket-query!)
(declare yesql-delete-oppija-session-query!)

(defn generate-new-random-key [] (crypto/url-part 32))

(defn key-hash
  "Istuntoavaimen SHA-256-tiiviste heksadesimaaleina. Avain on satunnainen 256-bittinen arvo, joten
   suolaa tai hidasta tiivistettä ei tarvita."
  [key]
  (crypto/sha256-hex key))

(defn persist-session! [key ticket data user-agent]
  ; Istunnon tiedot (mm. hetu) kirjataan ongelmanselvitystä varten, mutta ei avainta eikä CAS-tikettiä.
  (log/info "Persisting oppija session, data" data)
  (exec :db yesql-add-oppija-session-query! {:key    (key-hash key)
                                             :ticket ticket
                                             :data   (assoc data :user-agent user-agent)}))

(def ^:private legacy-key-pattern
  #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn- legacy-key?
  "Ennen avaimen tiivistämistä istunnon avain oli UUID, ja se tallennettiin sellaisenaan."
  [key]
  (boolean (re-matches legacy-key-pattern key)))

(defn- legacy-session
  "Siirtymävaihe: ennen käyttöönottoa luodut istunnot (enintään neljä tuntia) on tallennettu
   selväkielisellä UUID-avaimella ilman selaimen tunnistetta. Ne hyväksytään, jotta käyttöönotto ei
   kirjaa kirjautuneita hakijoita ulos kesken hakemuksen täytön. Vain UUID-muotoinen avain haetaan
   selväkielisenä, jotta tietokannan tiivisteellä ei voi kirjautua, eikä uusia istuntoja (joilla on
   aina selaimen tunniste) hyväksytä ilman tunnistetta. Voidaan poistaa, kun käyttöönotosta on
   kulunut yli neljä tuntia."
  [key]
  (when (legacy-key? key)
    (when-let [session (first (exec-conn :db yesql-read-oppija-session-query {:key key}))]
      (when-not (contains? (:data session) :user-agent)
        session))))

(defn read-session
  "Voimassa oleva istunto, jos avain ja selaimen tunniste vastaavat kirjautumista. Siirtymävaiheessa
   hyväksytään myös ennen käyttöönottoa luotu istunto ilman selaimen tunnistetta (ks. legacy-session)."
  [key user-agent]
  (when key
    (let [session (first (exec-conn :db yesql-read-oppija-session-query {:key (key-hash key)}))]
      (cond
        (and session
             (some? user-agent)
             (= user-agent (get-in session [:data :user-agent])))
        (assoc session :logged-in true)

        session
        (do
          (log/warn "Oppija session used with a different user agent, ignoring it")
          {:logged-in false})

        :else
        (if-let [legacy (legacy-session key)]
          (assoc legacy :logged-in true)
          {:logged-in false})))))

(defn delete-session-by-ticket! [ticket]
  (log/warn "Deleting session with ticket " ticket)
  (exec-conn :db yesql-delete-oppija-session-by-ticket-query! {:ticket ticket}))

(defn delete-session-by-key! [key]
  (log/warn "Deleting oppija session by key")
  (when key
    (let [deleted (exec-conn :db yesql-delete-oppija-session-query! {:key (key-hash key)})]
      (if (legacy-key? key)
        (+ deleted (exec-conn :db yesql-delete-oppija-session-query! {:key key}))
        deleted))))
