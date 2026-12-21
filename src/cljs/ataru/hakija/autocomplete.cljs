(ns ataru.hakija.autocomplete)

;; "new-password" estää Chromea täyttämästä kenttää automaattisesti, koska
;; Chrome ei noudata arvoa "off".
(def autocomplete-off "new-password")

;; Henkilötietomoduulin tekstikentät, joiden tarkoitus on kuvattavissa
;; HTML:n autocomplete-arvolla (WCAG 1.3.5). Kentät, joille ei ole
;; vastaavaa arvoa (esim. henkilötunnus, passin numero, syntymäpaikka,
;; kutsumanimi), jäävät automaattitäytön ulkopuolelle.
(def ^:private person-info-autocomplete
  {:first-name    "given-name"
   :last-name     "family-name"
   :email         "email"
   :phone         "tel"
   :address       "address-line1"
   :postal-code   "postal-code"
   :postal-office "address-level2"
   :city          "address-level2"
   :birth-date    "bday"})

(defn autocomplete-value
  "Palauttaa teksti- tai sähköpostikentän autocomplete-arvon. Henkilötietokentille annetaan
  kentän tarkoitus, muille kentille automaattitäyttö estetään. Virkailijan
  muokatessa hakemusta automaattitäyttö estetään aina, jottei selain tarjoa
  virkailijan omia tietoja hakijan tiedoiksi."
  [field-id virkailija?]
  (or (when-not virkailija?
        (get person-info-autocomplete (keyword field-id)))
      autocomplete-off))
