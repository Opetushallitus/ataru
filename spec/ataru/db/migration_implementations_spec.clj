(ns ataru.db.migration-implementations-spec
  (:require [ataru.component-data.person-info-module :refer [payment-module-nationality-visibility-conditions]]
            [ataru.db.db :as db]
            [ataru.db.migration-implementations :as migration-implementations]
            [ataru.fixtures.form :as form-fixtures]
            [ataru.forms.form-store :as form-store]
            [ataru.log.audit-log :as audit-log]
            [ataru.util :as util]
            [clojure.java.jdbc :as jdbc]
            [speclj.core :refer [it describe tags should= should-not= should-not-be-nil should-be-nil after around]]))

(def form-key "payment-module-migration-test-form")
(def locked-by-oid "1.2.246.562.24.00000000001")

(defn- clean! []
  (jdbc/with-db-transaction [conn {:datasource (db/get-datasource :db)}]
    (jdbc/delete! conn :forms ["key = ?" form-key])))

(defn- create-locked-form-with-copied-payment-module! []
  (jdbc/execute! {:datasource (db/get-datasource :db)}
                 ["INSERT INTO virkailija (oid, first_name, last_name) VALUES (?, 'Testi', 'Virkailija') ON CONFLICT DO NOTHING"
                  locked-by-oid])
  (form-store/create-new-form! (assoc form-fixtures/person-info-form
                                      :locked "now()"
                                      :locked-by locked-by-oid)
                               form-key))

(defn- nationality-field [form]
  (->> (util/flatten-form-fields (:content form))
       (filter #(= "nationality" (:id %)))
       first))

(describe "add-payment-module-rules-to-person-info migration"
  (tags :unit :database)

  (around [spec]
    (with-redefs [migration-implementations/audit-logger (atom (audit-log/new-dummy-audit-logger))]
      (spec)))

  (after
    (clean!))

  (it "adds payment module rules to nationality field and keeps form locked"
    (let [original (create-locked-form-with-copied-payment-module!)]
      (migration-implementations/add-payment-module-rules-to-person-info)
      (let [migrated    (form-store/fetch-by-key-for-kk-payment-module-job form-key)
            nationality (nationality-field migrated)]
        (should-not-be-nil (:locked migrated))
        (should= locked-by-oid (:locked-by migrated))
        (should-not= (:id original) (:id migrated))
        (should= payment-module-nationality-visibility-conditions
                 (:section-visibility-conditions nationality))
        (should-be-nil (get-in nationality [:koodisto-source :default-option])))))

  (it "does not create a new version when form is already up to date"
    (create-locked-form-with-copied-payment-module!)
    (migration-implementations/add-payment-module-rules-to-person-info)
    (let [first-run-id (:id (form-store/fetch-by-key-for-kk-payment-module-job form-key))]
      (migration-implementations/add-payment-module-rules-to-person-info)
      (should= first-run-id (:id (form-store/fetch-by-key-for-kk-payment-module-job form-key))))))
