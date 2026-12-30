(ns ataru.virkailija.editor.form-diff-spec
  (:require [ataru.component-data.kk-application-payment-module :as payment-module]
            [ataru.component-data.person-info-module :as pm]
            [ataru.virkailija.editor.form-diff :as form-diff]
            [speclj.core :refer [describe it should= should-throw tags]]))

(def ^:private saved-form
  {:key        "form-diff-spec"
   :name       {:fi "Lomake"}
   :languages  [:fi]
   :properties {}
   :content    [(pm/person-info-module :onr)]})

(def ^:private form-with-copied-payment-module
  (update saved-form :content conj (payment-module/kk-application-payment-module)))

(defn- with-person-info-module [form version]
  (update form :content
          (partial mapv #(if (= :person-info (keyword (:module %)))
                           (pm/person-info-module version)
                           %))))

(defn- save-on-server
  "Mallintaa palvelimen tallennuksen: operaatiot sovelletaan viimeisimpään versioon ja
  henkilötieto-osio korjataan kuten post-formissa."
  [latest-form snapshot form]
  (-> (form-diff/apply-operations latest-form (form-diff/as-operations snapshot form))
      (pm/ensure-payment-module-person-info)))

(describe "editor save with a copied payment module"
  (tags :unit)

  (it "keeps the editor snapshot in sync with the server when the editor applies the same person info fix"
    (let [sent           (pm/ensure-payment-module-person-info form-with-copied-payment-module)
          server-form    (save-on-server saved-form saved-form sent)
          changed-module (pm/ensure-payment-module-person-info
                           (with-person-info-module form-with-copied-payment-module :muu))
          server-form-2  (save-on-server server-form sent changed-module)]
      (should= (:content server-form) (:content sent))
      (should= (:content server-form-2) (:content changed-module))
      (should= ["muu" payment-module/kk-application-payment-wrapper-key]
               (mapv :id (:content server-form-2)))))

  (it "fails to change the person info module if the editor snapshot lacks the server fix"
    (let [server-form (save-on-server saved-form saved-form form-with-copied-payment-module)]
      (should-throw clojure.lang.ExceptionInfo "Poistettavasta osiosta oli uudempi versio."
                    (save-on-server server-form
                                    form-with-copied-payment-module
                                    (with-person-info-module form-with-copied-payment-module :muu))))))
