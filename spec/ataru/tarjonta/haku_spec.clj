(ns ataru.tarjonta.haku-spec
  (:require [ataru.tarjonta.haku :as haku]
            [speclj.core :refer [describe it should should-not tags]]))

(describe "toisen-asteen-haku?"
  (tags :unit)

  (it "tunnistaa toisen asteen kohdejoukot versiosta ja yhteishausta riippumatta"
    (doseq [koodi   ["11" "15" "16" "20" "21" "23" "24"]
            versio  ["" "#1" "#2"]
            yhteishaku? [true false]]
      (should (haku/toisen-asteen-haku? {:kohdejoukko-uri (str "haunkohdejoukko_" koodi versio)
                                         :yhteishaku      yhteishaku?}))))

  (it "ei tunnista muita kohdejoukkoja"
    (doseq [koodi ["1" "10" "12" "13" "14" "17" "18" "19" "22"]]
      (should-not (haku/toisen-asteen-haku? {:kohdejoukko-uri (str "haunkohdejoukko_" koodi "#1")}))))

  (it "ei kaadu, kun haku tai kohdejoukko puuttuu"
    (should-not (haku/toisen-asteen-haku? nil))
    (should-not (haku/toisen-asteen-haku? {:kohdejoukko-uri nil}))))

(describe "toisen-asteen-yhteishaku?"
  (tags :unit)

  (it "vaatii sekä kohdejoukon että yhteishaun"
    (should (haku/toisen-asteen-yhteishaku? {:kohdejoukko-uri "haunkohdejoukko_11#1" :yhteishaku true}))
    (should-not (haku/toisen-asteen-yhteishaku? {:kohdejoukko-uri "haunkohdejoukko_11#1" :yhteishaku false}))
    (should-not (haku/toisen-asteen-yhteishaku? {:kohdejoukko-uri "haunkohdejoukko_23#1" :yhteishaku true}))
    (should-not (haku/toisen-asteen-yhteishaku? nil))))
