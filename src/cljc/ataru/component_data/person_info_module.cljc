(ns ataru.component-data.person-info-module
  (:require [ataru.component-data.component :as component]
            [ataru.util :as util]
            [ataru.translations.texts :refer [person-info-module-texts general-texts]]
            [clojure.walk]
            [com.rpl.specter :refer [select walker]]
            [ataru.component-data.kk-application-payment-module :refer [kk-application-payment-wrapper-key
                                                                        has-payment-module?]]
            [ataru.koodisto.koodisto-codes :refer [finland-country-code aland-country-code]]
            [ataru.constants :refer [system-metadata]]))

(def person-info-module-keys {:onr "onr" :onr-2nd "onr-2nd" :onr-kk-application-payment "onr-kk-application-payment" :onr-astu "onr-astu" :muu "muu"})

; validators defined in ataru.hakija.application-validators

(defn ^:private text-field
  [labels & {:keys [size id validators rules params blur-rules exclude-from-answers-if-hidden metadata] :or
                   {size "M" validators [:required] rules {} params {} blur-rules {} exclude-from-answers-if-hidden false}}]
  (-> (component/text-field metadata)
      (assoc :id id)
      (assoc :rules rules)
      (assoc :label labels)
      (assoc :validators validators)
      (assoc-in [:params :size] size)
      (cond-> (not (empty? params)) (assoc :params params))
      (cond-> (not (empty? blur-rules)) (assoc :blur-rules blur-rules))
      (cond-> exclude-from-answers-if-hidden (assoc :exclude-from-answers-if-hidden true))))

(defn ^:private first-name-component
  [metadata]
  (text-field (:forenames person-info-module-texts)
              :id :first-name
              :metadata metadata
              :blur-rules {:prefill-preferred-first-name :main-first-name}))

(defn ^:private preferred-name-component
  [metadata]
  (text-field (:main-forename person-info-module-texts)
              :size "S"
              :id :preferred-name
              :metadata metadata
              :validators [:required :main-first-name]))

(defn ^:private first-name-section
  [metadata]
  (component/row-section [(first-name-component metadata)
                          (preferred-name-component metadata)]
    metadata))

(defn ^:private last-name-component
  [metadata]
  (text-field (:surname person-info-module-texts) :id :last-name :metadata metadata))

(defn ^:private dropdown-option
  [value labels & {:keys [default-value] :or {default-value false}}]
  (-> (component/dropdown-option "0")
      (merge {:value value :label labels}
             (when default-value
               {:default-value default-value}))))

(defn ^:private nationality-component
  [metadata gender?]
  (-> (component/question-group metadata)
      (merge {:children [(merge (dissoc (component/dropdown metadata) :validators)
                                {:label           (:nationality person-info-module-texts)
                                 :options         []
                                 :id              :nationality
                                 :validators      [:required]
                                 :rules           (if gender?
                                                    {:toggle-ssn-based-fields nil}
                                                    {:toggle-ssn-based-fields-without-gender nil})
                                 :koodisto-source {:uri "maatjavaltiot2" :version 2 :default-option "Suomi"}})]})))

(def payment-module-nationality-visibility-conditions
  "Kansalaisuuskentän säännöt, jotka piilottavat hakemusmaksumoduulin Suomen ja Ahvenanmaan kansalaisilta."
  [{:section-name kk-application-payment-wrapper-key
    :condition    {:comparison-operator "="
                   :data-type           "str"
                   :answer-compared-to  finland-country-code}}
   {:section-name kk-application-payment-wrapper-key
    :condition    {:comparison-operator "="
                   :data-type           "str"
                   :answer-compared-to  aland-country-code}}])

(defn ^:private nationality-component-for-application-payment
  [metadata gender?]
  (-> (component/question-group metadata)
      (merge {:children [(merge (dissoc (component/dropdown metadata) :validators)
                                {:label           (:nationality person-info-module-texts)
                                 :options         []
                                 :id              :nationality
                                 :validators      [:required]
                                 :section-visibility-conditions payment-module-nationality-visibility-conditions
                                 :rules           (if gender?
                                                    {:toggle-ssn-based-fields nil}
                                                    {:toggle-ssn-based-fields-without-gender nil})
                                 :koodisto-source {:uri "maatjavaltiot2" :version 2}})]})))

(defn- country-of-residence-component
  [metadata]
  (-> (dissoc (component/dropdown metadata) :options)
      (merge {:label (:country-of-residence person-info-module-texts)
              :validators [:required]
              :rules {:change-country-of-residence nil}
              :id :country-of-residence
              :koodisto-source {:uri "maatjavaltiot2" :version 2 :default-option "Suomi"}})))

(defn- have-finnish-ssn-component
  [metadata gender?]
  (-> (component/dropdown metadata)
      (merge {:label (:have-finnish-ssn person-info-module-texts)
              :rules (if gender?
                       {:toggle-ssn-based-fields nil}
                       {:toggle-ssn-based-fields-without-gender nil})
              :no-blank-option true
              :exclude-from-answers true
              :id :have-finnish-ssn})
      (assoc :options [(dropdown-option "true" (:yes general-texts) :default-value true)
                       (dropdown-option "false" (:no general-texts))])))

(defn ^:private ssn-component
  [metadata gender?]
  (assoc (text-field (:ssn person-info-module-texts) :size "S" :id :ssn :metadata metadata)
         :rules (if gender?
                  {:toggle-ssn-based-fields nil}
                  {:toggle-ssn-based-fields-without-gender nil})
         :validators [:ssn :required]))

(defn ^:private gender-section
  [metadata]
  (-> (dissoc (component/dropdown metadata) :options)
      (merge {:label           (:gender person-info-module-texts)
              :validators      [:required]
              :id              :gender
              :koodisto-source {:uri "sukupuoli" :version 1}})))

(defn ^:private birthdate-and-gender-component
  [metadata]
  (component/row-section
    [(merge-with merge
                 (text-field
                   (:birth-date person-info-module-texts)
                   :size "S"
                   :id :birth-date
                   :metadata metadata
                   :validators [:past-date :required])
                 {:params {:placeholder (:date-formats person-info-module-texts)}
                  :rules {:toggle-birthdate-based-fields nil}})
     (gender-section metadata)]
    metadata))

(defn ^:private birthdate-component
  [metadata]
  (component/row-section
    [(merge-with merge
       (text-field
         (:birth-date person-info-module-texts)
         :size "S"
         :id :birth-date
         :metadata metadata
         :validators [:past-date :required])
       {:params {:placeholder (:date-formats person-info-module-texts)}
        :rules {:toggle-birthdate-based-fields nil}})]
    metadata))

(defn- ssn-birthdate-gender-wrapper
  [metadata]
  (assoc
   (component/row-section
     [(ssn-component metadata true)
      (birthdate-and-gender-component metadata)]
     metadata)
   :child-validator :birthdate-and-gender-component))

(defn- ssn-birthdate-wrapper
  [metadata]
  (assoc
   (component/row-section
     [(ssn-component metadata false)
      (birthdate-component metadata)]
     metadata)
   :child-validator :ssn-or-birthdate-component))

(defn- passport-number
  [metadata]
  (text-field (:passport-number person-info-module-texts)
              :size "M" :id :passport-number  :validators [] :metadata metadata))

(defn- national-id-number
  [metadata]
  (text-field (:national-id-number person-info-module-texts)
              :size "M" :id :national-id-number :validators [] :metadata metadata))

(defn- birthplace
  [metadata]
  (text-field (:birthplace person-info-module-texts)
              :size "M" :id :birthplace :validators [:birthplace] :metadata metadata))

(defn ^:private email-component
  [metadata]
  (text-field (:email person-info-module-texts) :id :email :validators [:required :email] :metadata metadata))

(defn ^:private email-optional-component
  [metadata]
  (text-field (:email person-info-module-texts) :id :email :metadata metadata :validators [:email-optional]))

(defn ^:private phone-component
  [metadata]
  (text-field (:phone person-info-module-texts) :id :phone :validators [:required :phone] :metadata metadata))

(defn ^:private street-address-component
  [metadata]
  (text-field (:address person-info-module-texts) :size "M" :id :address :metadata metadata))

(defn ^:private home-town-component
  [metadata]
  (merge (dissoc (component/dropdown metadata) :options)
         {:label (:home-town person-info-module-texts)
          :id :home-town
          :validators [:home-town]
          :koodisto-source {:uri "kunta" :version 2}
          :exclude-from-answers-if-hidden true}))

(defn- city-component
  [metadata]
  (text-field (:city person-info-module-texts)
              :id :city
              :metadata metadata
              :validators [:city]
              :exclude-from-answers-if-hidden true))

(defn ^:private postal-code-component
  [metadata]
  (text-field
    (:postal-code person-info-module-texts)
    :size "S"
    :id :postal-code
    :metadata metadata
    :rules {:select-postal-office-based-on-postal-code :postal-office}
    :validators [:postal-code]))

(defn ^:private postal-office-component
  [metadata]
  (text-field (:postal-office person-info-module-texts)
              :id :postal-office
              :metadata metadata
              :validators [:postal-office]
              :exclude-from-answers-if-hidden true))

(defn ^:private postal-office-section
  [metadata]
  (component/row-section [(postal-code-component metadata)
                          (postal-office-component metadata)]
    metadata))

(defn ^:private native-language-section
  [metadata]
  (-> (dissoc (component/dropdown metadata) :options)
      (merge {:label (:language person-info-module-texts)
              :validators [:required]
              :id :language
              :koodisto-source {:uri "kieli" :version 1 :default-option "suomi"}
              :rules {:toggle-arvosanat-module-aidinkieli-ja-kirjallisuus-oppiaineet nil}})))

(defn onr-person-info-module [metadata]
  [(first-name-section metadata)
   (last-name-component metadata)
   (nationality-component metadata true)
   (have-finnish-ssn-component metadata true)
   (ssn-birthdate-gender-wrapper metadata)
   (birthplace metadata)
   (passport-number metadata)
   (national-id-number metadata)
   (email-component metadata)
   (phone-component metadata)
   (country-of-residence-component metadata)
   (street-address-component metadata)
   (postal-office-section metadata)
   (home-town-component metadata)
   (city-component metadata)
   (native-language-section metadata)])

(defn onr-kk-application-payment-person-info-module [metadata]
  [(first-name-section metadata)
   (last-name-component metadata)
   (nationality-component-for-application-payment metadata true)
   (have-finnish-ssn-component metadata true)
   (ssn-birthdate-gender-wrapper metadata)
   (birthplace metadata)
   (passport-number metadata)
   (national-id-number metadata)
   (email-component metadata)
   (phone-component metadata)
   (country-of-residence-component metadata)
   (street-address-component metadata)
   (postal-office-section metadata)
   (home-town-component metadata)
   (city-component metadata)
   (native-language-section metadata)])

(defn onr-astu-person-info-module [metadata]
  [(first-name-section metadata)
   (last-name-component metadata)
   (nationality-component metadata true)
   (have-finnish-ssn-component metadata true)
   (ssn-birthdate-gender-wrapper metadata)
   (birthplace metadata)
   (passport-number metadata)
   (national-id-number metadata)
   (email-component metadata)
   (phone-component metadata)
   (country-of-residence-component metadata)
   (street-address-component metadata)
   (postal-office-section metadata)
   (home-town-component metadata)
   (city-component metadata)
   (native-language-section metadata)])

(defn onr-2nd-person-info-module [metadata]
  [(first-name-section metadata)
   (last-name-component metadata)
   (nationality-component metadata true)
   (have-finnish-ssn-component metadata true)
   (ssn-birthdate-gender-wrapper metadata)
   (birthplace metadata)
   (passport-number metadata)
   (national-id-number metadata)
   (email-optional-component metadata)
   (phone-component metadata)
   (country-of-residence-component metadata)
   (street-address-component metadata)
   (postal-office-section metadata)
   (home-town-component metadata)
   (city-component metadata)
   (native-language-section metadata)])

(defn muu-person-info-module [metadata]
  [(first-name-section metadata)
   (last-name-component metadata)
   (nationality-component metadata false)
   (have-finnish-ssn-component metadata false)
   (ssn-birthdate-wrapper metadata)
   (email-component metadata)
   (phone-component metadata)
   (country-of-residence-component metadata)
   (street-address-component metadata)
   (postal-office-section metadata)
   (home-town-component metadata)
   (city-component metadata)])

(defn person-info-module
  ([]
   (person-info-module :onr))
  ([version]
  (merge (component/form-section system-metadata)
         {:label           (:label person-info-module-texts)
          :label-amendment (:label-amendment person-info-module-texts)
          :id              (version person-info-module-keys)
          :children        (cond
                             (= version :muu)
                             (muu-person-info-module system-metadata)

                             (= version :onr-2nd)
                             (onr-2nd-person-info-module system-metadata)

                             (= version :onr-kk-application-payment)
                             (onr-kk-application-payment-person-info-module system-metadata)

                             (= version :onr-astu)
                             (onr-astu-person-info-module system-metadata)

                             :else (onr-person-info-module system-metadata))
          :module          :person-info})))


(def person-info-questions
  (->> (person-info-module)
       :children
       util/flatten-form-fields
       (map (comp name :id))
       set))

(defn muu-person-info-module?
  [form]
  (->> (select (walker #(= (:module %) "person-info")) form)
       (first)
       :id
       (= "muu")))

(defn- nationality-field? [x]
  (and (map? x)
       (some? (:id x))
       (= "nationality" (name (:id x)))
       (contains? x :koodisto-source)))

(defn- add-payment-module-rules-to-nationality [field]
  (-> field
      (update :section-visibility-conditions
              (fn [conditions]
                (vec (distinct (concat conditions payment-module-nationality-visibility-conditions)))))
      (update :koodisto-source dissoc :default-option)))

(defn- payment-module-person-info-section [section]
  (clojure.walk/prewalk #(if (nationality-field? %)
                           (add-payment-module-rules-to-nationality %)
                           %)
                        section))

(defn ensure-payment-module-person-info
  "Varmistaa, että hakemusmaksumoduulin sisältävän lomakkeen henkilötieto-osio piilottaa moduulin
   Suomen ja Ahvenanmaan kansalaisilta eikä tarjoa Suomea kansalaisuuden oletuksena.

   Kansalaisuuskenttä muutetaan samanlaiseksi kuin maksumoduulin henkilötietomoduulissa. Henkilötietomoduulin
   tunniste säilyy, koska editori viittaa osioihin tunnisteella eikä lataa lomaketta uudelleen tallennuksen
   jälkeen. Sama muutos tehdään sekä palvelimella tallennuksessa että editorissa ennen tallennusta, jotta
   editorin tieto tallennetusta lomakkeesta vastaa palvelimen versiota. Maksumoduuliin ei kosketa, joten
   lomakkeelle muokatut ohjetekstit säilyvät. Lomake ilman maksumoduulia palautetaan sellaisenaan."
  [form]
  (if (has-payment-module? form)
    (update form :content
            (fn [sections]
              (mapv (fn [section]
                      (if (= :person-info (keyword (:module section)))
                        (payment-module-person-info-section section)
                        section))
                    sections)))
    form))
