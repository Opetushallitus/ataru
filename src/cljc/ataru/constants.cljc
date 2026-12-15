(ns ataru.constants)

(def hakutapa-jatkuva-haku "hakutapa_03")
(def hakutapa-joustava-haku "hakutapa_04")

(def auth-type-strong "strong")
(def auth-type-eidas "eidas")

(def system-metadata
  {:created-by  {:name "system"
                 :oid  "system"
                 :date "1970-01-01T00:00:00Z"}
   :modified-by {:name "system"
                 :oid  "system"
                 :date "1970-01-01T00:00:00Z"}})

(def default-lomaketyyppi "opiskelijavalinta")

(def information-request-subject-max-length 120)
