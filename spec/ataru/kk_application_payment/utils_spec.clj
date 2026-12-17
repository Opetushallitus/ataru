(ns ataru.kk-application-payment.utils-spec
  (:require [ataru.component-data.kk-application-payment-module :as payment-module :refer [kk-application-payment-wrapper-key]]
            [ataru.component-data.person-info-module :refer [person-info-module
                                                             payment-module-nationality-visibility-conditions]]
            [ataru.util :as util]
            [ataru.kk-application-payment.utils :as utils]
            [ataru.component-data.component :as c]
            [speclj.core :refer [should should= should-not describe tags it]]
            [clojure.walk]))


(defn- nationality-field [form]
  (->> (util/flatten-form-fields (:content form))
       (filter #(= "nationality" (some-> (:id %) name)))
       first))

(defn- update-nationality-field [f form]
  (clojure.walk/prewalk #(if (and (map? %) (some? (:id %)) (= "nationality" (name (:id %))) (contains? % :koodisto-source))
                           (f %)
                           %)
                        form))

(describe "kk-application-payment-module"
          (tags :unit :payment)

          (it "form does not have application payment module"
              (should-not (utils/has-payment-module? {:content [{:id "not-payment"}]})))

          (it "form has application payment module"
              (should (utils/has-payment-module? {:content [(payment-module/kk-application-payment-module)]})))

          (it "injects payment module to form after person-info"
              (let [form            {:content [
                                               (c/form-section [])
                                               (c/form-section [])
                                               (c/form-section [])
                                               (c/form-section [])
                                               (person-info-module :onr)
                                               (c/form-section [])
                                               (c/form-section [])]}
                    injected-form  (utils/inject-payment-module-to-form form)]
                (should= kk-application-payment-wrapper-key (-> (:content injected-form)
                                                                (nth 5)
                                                                :id))))

          (it "injects payment module to form and updates person-info"
              (let [form          {:content [(person-info-module :onr)]}
                    injected-form (utils/inject-payment-module-to-form form)
                    ids           (map :id (:content injected-form))]
                (should= 2 (count ids))
                (should (some #(= % kk-application-payment-wrapper-key) ids))
                (should (some #(= % "onr-kk-application-payment") ids))))

          (it "adds payment module rules to nationality of copied payment module form without changing module id"
              (let [form          {:content [(person-info-module :onr)
                                             (payment-module/kk-application-payment-module)]}
                    updated-form  (utils/ensure-payment-module-person-info form)
                    person-info   (first (:content updated-form))]
                (should= "onr" (:id person-info))
                (should= payment-module-nationality-visibility-conditions
                         (:section-visibility-conditions (nationality-field updated-form)))
                (should-not (contains? (:koodisto-source (nationality-field updated-form)) :default-option))))

          (it "makes nationality of copied payment module form equal to payment module person info"
              (let [form         {:content [(person-info-module :onr)
                                            (payment-module/kk-application-payment-module)]}
                    updated-form (utils/ensure-payment-module-person-info form)]
                (should= (dissoc (nationality-field {:content [(person-info-module :onr-kk-application-payment)]}) :children-of)
                         (dissoc (nationality-field updated-form) :children-of))))

          (it "does not change payment module section"
              (let [payment-section (assoc-in (payment-module/kk-application-payment-module) [:label :fi] "Muokattu otsikko")
                    form            {:content [(person-info-module :onr) payment-section]}
                    updated-form    (utils/ensure-payment-module-person-info form)]
                (should= payment-section (second (:content updated-form)))))

          (it "does not change form without payment module"
              (let [form {:content [(person-info-module :onr)]}]
                (should= form (utils/ensure-payment-module-person-info form))))

          (it "does not change form with payment module person info"
              (let [form (utils/inject-payment-module-to-form {:content [(person-info-module :onr)]})]
                (should= (:content form) (:content (utils/ensure-payment-module-person-info form)))))

          (it "keeps other visibility conditions of nationality and does not duplicate rules"
              (let [other-condition {:section-name "other-section"
                                     :condition    {:comparison-operator "="
                                                    :data-type           "str"
                                                    :answer-compared-to  "752"}}
                    form            (->> {:content [(person-info-module :onr-kk-application-payment)
                                                    (payment-module/kk-application-payment-module)]}
                                         (update-nationality-field
                                           #(update % :section-visibility-conditions conj other-condition)))
                    updated-form    (utils/ensure-payment-module-person-info form)]
                (should= (conj payment-module-nationality-visibility-conditions other-condition)
                         (:section-visibility-conditions (nationality-field updated-form)))))

          (it "adds payment module rules to nationality of other person info module versions"
              (let [form         {:content [(person-info-module :muu)
                                            (payment-module/kk-application-payment-module)]}
                    updated-form (utils/ensure-payment-module-person-info form)]
                (should= "muu" (:id (first (:content updated-form))))
                (should= payment-module-nationality-visibility-conditions
                         (:section-visibility-conditions (nationality-field updated-form))))))
