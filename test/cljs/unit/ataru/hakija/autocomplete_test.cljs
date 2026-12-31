(ns ataru.hakija.autocomplete-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [ataru.hakija.autocomplete :as autocomplete]))

(deftest autocomplete-value-test
  (testing "person info fields get their purpose"
    (is (= "given-name" (autocomplete/autocomplete-value :first-name false)))
    (is (= "family-name" (autocomplete/autocomplete-value "last-name" false)))
    (is (= "email" (autocomplete/autocomplete-value :email false)))
    (is (= "tel" (autocomplete/autocomplete-value :phone false)))
    (is (= "address-line1" (autocomplete/autocomplete-value :address false)))
    (is (= "postal-code" (autocomplete/autocomplete-value :postal-code false)))
    (is (= "address-level2" (autocomplete/autocomplete-value :postal-office false)))
    (is (= "address-level2" (autocomplete/autocomplete-value :city false)))
    (is (= "bday" (autocomplete/autocomplete-value :birth-date false))))
  (testing "fields without a matching purpose keep autofill disabled"
    (doseq [id [:ssn :passport-number :national-id-number :birthplace :preferred-name
                :verify-email "4d0a1b2c-0000-4000-8000-000000000000"]]
      (is (= "new-password" (autocomplete/autocomplete-value id false)) (str id))))
  (testing "autofill is disabled when virkailija edits the application"
    (is (= "new-password" (autocomplete/autocomplete-value :first-name true)))
    (is (= "new-password" (autocomplete/autocomplete-value :email true)))))
