(ns ataru.tarjonta.haku
  (:require [clojure.string :as string]
            [ataru.constants :refer [hakutapa-jatkuva-haku]]))

(def ^:private toisen-asteen-kohdejoukot
  #{"haunkohdejoukko_11"    ; Perusopetuksen jälkeisen koulutuksen yhteishaku
    "haunkohdejoukko_15"    ; Ammatillinen peruskoulutus erityisopetuksena
    "haunkohdejoukko_16"    ; Valmentava ja kuntouttava koulutus (TELMA)
    "haunkohdejoukko_20"    ; Erityisopetuksena järjestettävä ammatillinen koulutus
    "haunkohdejoukko_21"    ; Yhteishaun ulkopuolinen lukiokoulutus
    "haunkohdejoukko_23"    ; Ammatillinen koulutus
    "haunkohdejoukko_24"})  ; Lukiokoulutus

(defn- kohdejoukko-ilman-versiota
  [haku]
  (some-> (:kohdejoukko-uri haku)
          (string/split #"#")
          first))

(defn toisen-asteen-yhteishaku?
  [haku]
  (boolean
    (and (:yhteishaku haku)
         (= "haunkohdejoukko_11" (kohdejoukko-ilman-versiota haku)))))

(defn toisen-asteen-haku?
  [haku]
  (contains? toisen-asteen-kohdejoukot (kohdejoukko-ilman-versiota haku)))

(defn jatkuva-haku?
  [haku]
  (some-> (:hakutapa-uri haku)
          (string/starts-with? hakutapa-jatkuva-haku)))

