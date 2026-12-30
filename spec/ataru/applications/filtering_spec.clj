(ns ataru.applications.filtering-spec
  (:require [ataru.applications.filtering :as filtering]
            [speclj.core :refer [describe it should should-not tags]]))

(def exempt-country-codes #{"246" "250" "752" "756"})

(describe "only-payment-obligated?"
  (tags :unit)

  (it "on tosi vain, kun suodatin on valittu"
    (should (filtering/only-payment-obligated? {:only-payment-obligated {:obligated true}}))
    (should-not (filtering/only-payment-obligated? {:only-payment-obligated {:obligated false}}))
    (should-not (filtering/only-payment-obligated? {}))
    (should-not (filtering/only-payment-obligated? nil))))

(describe "payment-obligated-by-nationality?"
  (tags :unit)

  (it "on tosi, kun mikään kansalaisuus ei vapauta maksusta"
    (should (filtering/payment-obligated-by-nationality? exempt-country-codes ["784"]))
    (should (filtering/payment-obligated-by-nationality? exempt-country-codes ["784" "840"])))

  (it "on epätosi, kun yksikin kansalaisuus vapauttaa maksusta"
    (should-not (filtering/payment-obligated-by-nationality? exempt-country-codes ["246"]))
    (should-not (filtering/payment-obligated-by-nationality? exempt-country-codes ["756"]))
    (should-not (filtering/payment-obligated-by-nationality? exempt-country-codes ["784" "250"])))

  (it "on tosi, kun kansalaisuutta ei tiedetä"
    (should (filtering/payment-obligated-by-nationality? exempt-country-codes []))
    (should (filtering/payment-obligated-by-nationality? exempt-country-codes nil))))

(def all-person-filters {:only-ssn        {:with-ssn true :without-ssn true}
                         :only-identified {:identified true :unidentified true}})

(describe "person-info-needed-to-filter?"
  (tags :unit)

  (it "ei tarvitse henkilötietoja, kun henkilösuodattimet ovat oletusarvoissa"
    (should-not (filtering/person-info-needed-to-filter?
                  (assoc all-person-filters :only-payment-obligated {:obligated false}))))

  (it "tarvitsee henkilötiedot lukuvuosimaksuvelvollisten suodatukseen"
    (should (filtering/person-info-needed-to-filter?
              (assoc all-person-filters :only-payment-obligated {:obligated true}))))

  (it "tarvitsee henkilötiedot hetu-suodatukseen"
    (should (filtering/person-info-needed-to-filter?
              (assoc-in all-person-filters [:only-ssn :without-ssn] false)))))
