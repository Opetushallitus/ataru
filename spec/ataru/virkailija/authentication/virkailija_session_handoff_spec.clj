(ns ataru.virkailija.authentication.virkailija-session-handoff-spec
  (:require [ataru.applications.application-access-control :as aac]
            [ataru.db.db :as db]
            [ataru.virkailija.authentication.virkailija-session-handoff :as handoff]
            [clj-ring-db-session.session.session-store :as session-store]
            [speclj.core :refer [before describe it should should-be-nil should-not-be-nil should= tags]]
            [yesql.core :as sql]))

(declare yesql-upsert-virkailija<!)
(sql/defqueries "sql/virkailija-queries.sql")

(def ^:private virkailija-oid "1.2.246.562.24.00000001213")

(defn- store []
  (session-store/create-session-store (db/get-datasource :db)))

(defn- now-seconds []
  (quot (System/currentTimeMillis) 1000))

(defn save-virkailija-session!
  "Tallentaa virkailijan istunnon samaan muotoon kuin virkailijan sovellus."
  [session-key data]
  (session-store/delete-data (store) session-key)
  (session-store/add-data (store) session-key
                          (merge {:identity                                    {:oid virkailija-oid :ticket "ST-1"}
                                  :logged-in                                   true
                                  :user-agent                                  "test-browser"
                                  :ring.middleware.session-timeout/idle-timeout (+ (now-seconds) 3600)}
                                 data)))

(describe "virkailija session handoff"
  (tags :unit :virkailija-edit)

  (before (db/exec :db yesql-upsert-virkailija<! {:oid        virkailija-oid
                                                  :first_name "Hemuli"
                                                  :last_name  "Hemuli?"}))

  (it "hashes the binding value with SHA-256"
    (should= "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824" (handoff/binding-hash "hello"))
    (should (re-matches #"[0-9a-f]{64}" (handoff/binding-hash (handoff/new-binding-value)))))

  (it "consumes a handoff token only once"
    (save-virkailija-session! "handoff-session-1" {})
    (let [token (handoff/create-handoff-token! {:key "handoff-session-1" :identity {:oid virkailija-oid}}
                                               "modify" "1.2.246.562.11.00000000000000000001" "hash")]
      (should= {:session_key    "handoff-session-1"
                :virkailija_oid virkailija-oid
                :purpose        "modify"
                :target         "1.2.246.562.11.00000000000000000001"
                :binding_hash   "hash"}
               (handoff/consume-handoff-token! token))
      (should-be-nil (handoff/consume-handoff-token! token))))

  (it "returns the virkailija session only while it is logged in and not idle expired"
    (save-virkailija-session! "handoff-session-2" {})
    (should-not-be-nil (handoff/read-virkailija-session "handoff-session-2"))
    (save-virkailija-session! "handoff-session-2" {:logged-in false})
    (should-be-nil (handoff/read-virkailija-session "handoff-session-2"))
    (save-virkailija-session! "handoff-session-2" {:ring.middleware.session-timeout/idle-timeout (- (now-seconds) 1)})
    (should-be-nil (handoff/read-virkailija-session "handoff-session-2"))
    (save-virkailija-session! "handoff-session-2" {:ring.middleware.session-timeout/idle-timeout nil})
    (should-be-nil (handoff/read-virkailija-session "handoff-session-2")))

  (it "ends the hakija session when the virkailija session ends"
    (save-virkailija-session! "handoff-session-3" {})
    (let [hakija-session-key (handoff/create-hakija-session! (handoff/read-virkailija-session "handoff-session-3")
                                                             "test-browser" "modify" "application-key")]
      (should= virkailija-oid (get-in (handoff/virkailija-session-for-hakija-session hakija-session-key "test-browser"
                                                                                     ["modify"] "application-key")
                                      [:identity :oid]))
      (save-virkailija-session! "handoff-session-3" {:logged-in false})
      (should-be-nil (handoff/virkailija-session-for-hakija-session hakija-session-key "test-browser"
                                                                    ["modify"] "application-key"))))

  (it "does not revive the hakija session when the virkailija logs in again with the same session key"
    (save-virkailija-session! "handoff-session-4" {})
    (let [hakija-session-key (handoff/create-hakija-session! (handoff/read-virkailija-session "handoff-session-4")
                                                             "test-browser" "modify" "application-key")]
      (save-virkailija-session! "handoff-session-4" {:identity {:oid virkailija-oid :ticket "ST-2"}})
      (should-be-nil (handoff/virkailija-session-for-hakija-session hakija-session-key "test-browser"
                                                                    ["modify"] "application-key"))))

  (it "allows filling a test application for any logged in virkailija and rejects unknown purposes"
    (should= true (handoff/authorized? nil nil nil {} "create-haku" "1.2.246.562.29.1"))
    (should= true (handoff/authorized? nil nil nil {} "create-form" "form-key"))
    (should= false (handoff/authorized? nil nil nil {} "unknown" "target")))

  (it "requires superuser for rewrite"
    (with-redefs [aac/applications-access-authorized? (constantly true)]
      (should= false (handoff/authorized? nil nil nil {:identity {:superuser false}} "rewrite" "key"))
      (should= true (handoff/authorized? nil nil nil {:identity {:superuser true}} "rewrite" "key")))))
