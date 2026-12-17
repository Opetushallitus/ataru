(ns ataru.hakija.application-handlers-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [ataru.hakija.application-handlers]))

(def filter-out-finnish-citizenship
  #'ataru.hakija.application-handlers/filter-out-finnish-citizenship)

(defn- form-content [person-info-id]
  [{:id "hakukohteet"}
   {:id       person-info-id
    :module   "person-info"
    :children [{:id       "nationality-group"
                :children [{:id      "nationality"
                            :options [{:value "246"} {:value "248"} {:value "752"}]}]}]}
   {:id "kk-application-payment-wrapper"}])

(defn- db [person-info-id]
  {:form          {:tarjonta {:maksullinen-kk-haku? true}
                   :content  (form-content person-info-id)}
   :oppija-session {:logged-in true :finnish-citizen false}
   :application   {:answers {:nationality {:values [[{:value ""}]]}}}})

(defn- nationality-option-values [db]
  (->> (get-in db [:form :content 1 :children 0 :children 0 :options])
       (map :value)))

(deftest filter-out-finnish-citizenship-test
  (testing "removes Finnish citizenship options from person info module of payment module"
    (is (= ["752"] (nationality-option-values (filter-out-finnish-citizenship (db "onr-kk-application-payment"))))))
  (testing "removes Finnish citizenship options when payment module is copied next to another person info module"
    (is (= ["752"] (nationality-option-values (filter-out-finnish-citizenship (db "onr")))))))
