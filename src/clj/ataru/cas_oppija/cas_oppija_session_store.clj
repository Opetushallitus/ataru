(ns ataru.cas-oppija.cas-oppija-session-store
  "Oppijan CAS-oppija-istunnot. Istunnon avain on kirjautumistunniste (evästeen arvo), joten
   tietokantaan tallennetaan vain sen SHA-256-tiiviste, eikä avainta kirjata lokiin. Istunto on
   sidottu selaimeen: kirjautumisen selaimen tunniste (User-Agent) tallennetaan, ja istunto kelpaa
   vain samalla tunnisteella."
  (:require
    [ataru.db.db :refer [exec exec-conn]]
    [ataru.util.random :as crypto]
    [taoensso.timbre :as log]
    [yesql.core :refer [defqueries]])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)))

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
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String key StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn persist-session! [key ticket data user-agent]
  (log/info "Persisting oppija session, auth-type" (:auth-type data))
  (exec :db yesql-add-oppija-session-query! {:key    (key-hash key)
                                             :ticket ticket
                                             :data   (assoc data :user-agent user-agent)}))

(defn read-session
  "Voimassa oleva istunto, jos avain ja selaimen tunniste vastaavat kirjautumista."
  [key user-agent]
  (when key
    (let [session (first (exec-conn :db yesql-read-oppija-session-query {:key (key-hash key)}))]
      (if (and session
               (some? user-agent)
               (= user-agent (get-in session [:data :user-agent])))
        (assoc session :logged-in true)
        (do
          (when session
            (log/warn "Oppija session used with a different user agent, ignoring it"))
          {:logged-in false})))))

(defn delete-session-by-ticket! [ticket]
  (log/warn "Deleting session with ticket " ticket)
  (exec-conn :db yesql-delete-oppija-session-by-ticket-query! {:ticket ticket}))

(defn delete-session-by-key! [key]
  (log/warn "Deleting oppija session by key")
  (when key
    (exec-conn :db yesql-delete-oppija-session-query! {:key (key-hash key)})))
