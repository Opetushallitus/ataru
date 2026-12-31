(ns ataru.hakija.application-form-components
  (:require [ataru.hakija.application-view-icons :as icons]
            [ataru.hakija.autocomplete :as autocomplete]
            [re-frame.core :refer [subscribe dispatch]]
            [cljs.core.match :refer-macros [match]]
            [ataru.application-common.application-field-common
             :as application-field
             :refer
             [answer-key
              required-hint
              scroll-to-anchor
              is-required-field?
              markdown-paragraph
              belongs-to-hakukohde-or-ryhma?]]
            [ataru.application.option-visibility :as option-visibility]
            [ataru.hakija.application-hakukohde-component :as hakukohde]
            [ataru.hakija.pohjakoulutusristiriita :as pohjakoulutusristiriita]
            [ataru.hakija.components.tutkinnot :as tutkinnot]
            [ataru.util :as util]
            [reagent.core :as r]
            [clojure.string :as string]
            [ataru.translations.translation-util :as tu]
            [ataru.hakija.components.form-field-label-component :as form-field-label-component]
            [ataru.hakija.components.hakija-dropdown-component :as dropdown-component]
            [ataru.hakija.components.generic-label-component :as generic-label-component]
            [ataru.hakija.components.info-text-component :as info-text-component]
            [ataru.hakija.components.question-hakukohde-names-component :as hakukohde-names-component]
            [ataru.hakija.arvosanat.arvosanat-render :as arvosanat]
            [ataru.hakija.render-generic-component :as generic-component]
            [ataru.hakija.components.attachment :as attachment]
            [ataru.application-common.accessibility-util :as a11y]
            [ataru.application-common.components.link-component :as link-component]
            [ataru.constants :as constants]))

(declare render-field)
(declare render-duplicate-fields)

(defn- text-field-size->class [size]
  (match size
         "S" "application__form-text-input__size-small"
         "M" "application__form-text-input__size-medium"
         "L" "application__form-text-input__size-large"
         :else "application__form-text-input__size-medium"))

(defn- email-verify-field-change [field-descriptor value verify-value]
  (dispatch [:application/set-email-verify-field field-descriptor value verify-value]))

(defn- handle-section-visibility-on-blur [field-descriptor value]
  (dispatch [:application/handle-section-visibility-conditions field-descriptor value]))

(defn- textual-field-change [field-descriptor value]
  (dispatch [:application/set-repeatable-application-field field-descriptor nil nil value]))

(defn textual-field-blur
  [field-descriptor]
  (dispatch [:application/run-rules (:blur-rules field-descriptor)]))

(defn- multi-value-field-change [field-descriptor question-group-idx value]
  (dispatch [:application/set-repeatable-application-field field-descriptor question-group-idx nil value]))

(defn- trimmed-or-empty-value [value]
  (clojure.string/trim (or value "")))

(defn- validation-error-id
  [form-field-id]
  (str form-field-id "-validation-error"))

(defn- validation-error-describedby
  [form-field-id errors]
  (when (not-empty (filter some? errors))
    {:aria-describedby (validation-error-id form-field-id)}))


(defn- validation-error
  [form-field-id errors]
  (let [languages @(subscribe [:application/default-languages])]
    (when (not-empty (filter #(some? %) errors))
      [:div.application__validation-error-dialog-container
       {:id (validation-error-id form-field-id) :role "alert"}
       (doall
         (map-indexed (fn [idx error]
                        (with-meta (util/non-blank-val error languages)
                                   {:key (str "error-" idx)}))
                      errors))])))

(defn info-element [field-descriptor _]
  (let [languages              (subscribe [:application/default-languages])
        application-identifier (subscribe [:application/application-identifier])
        header                 (util/non-blank-val (:label field-descriptor) @languages)
        text                   (util/non-blank-val (:text field-descriptor) @languages)]
    [:div.application__form-info-element.application__form-field
     (when (not-empty header)
       [:label.application__form-field-label [:span header]])
     (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
       [hakukohde-names-component/question-hakukohde-names field-descriptor :info-for-hakukohde])
     [markdown-paragraph text (-> field-descriptor :params :info-text-collapse) @application-identifier]]))

(defn modal-info-element [field-descriptor _]
  [info-element field-descriptor])

(defn- event->value [handler]
  (fn [evt]
    (let [value (-> evt .-target .-value)]
      (handler value))))

(defn- changed-in-background?
  "Kertoo, muuttuiko kentän arvo ilman, että kenttä on aktiivinen, esimerkiksi kun selain täyttää
   henkilötiedot automaattisesti toisesta kentästä aloitettuna. Silloin kenttä ei saa eikä menetä
   fokusta, joten muutos käsitellään kuten kentästä poistuminen."
  [evt]
  (not (identical? (.-target evt) (.-activeElement js/document))))

(defn email-field [field-descriptor idx]
      (let [id            (keyword (:id field-descriptor))
            size          (get-in field-descriptor [:params :size])
            size-class    (text-field-size->class size)
            languages     @(subscribe [:application/default-languages])
            form-field-id (application-field/form-field-id field-descriptor idx)
            local-state   (r/atom {:focused? false :focused-verify? false :value nil :value-verify nil})
            lang          @(subscribe [:application/form-language])
            text-main     (tu/get-hakija-translation :email-info-text lang)
            text-verify   (tu/get-hakija-translation :verify-email lang)
            cannot-view?  @(subscribe [:application/cannot-view? id])
            virkailija?   (subscribe [:application/virkailija?])]
           (fn [field-descriptor idx]
               (let [answer        @(subscribe [:application/answer id idx nil])
                     on-change     #(if idx
                                        (multi-value-field-change field-descriptor idx %)
                                        (textual-field-change field-descriptor %))
                     show-error?   @(subscribe [:application/show-validation-error-class? id idx nil])
                     value         (cond cannot-view?
                                         "***********"
                                         (:focused? @local-state)
                                         (:value @local-state)
                                         :else
                                         (:value answer))]
                    [:div.application__form-field
                     [form-field-label-component/form-field-label field-descriptor form-field-id]
                     [:div.application__form-info-element
                      [markdown-paragraph text-main false nil]]
                     [:input.application__form-text-input
                      (merge {:id            form-field-id
                              :type          "text"
                              :placeholder   (when-let [input-hint (-> field-descriptor :params :placeholder)]
                                                       (util/non-blank-val input-hint languages))
                              :class         (str size-class
                                                  (if show-error?
                                                      " application__form-field-error"
                                                      " application__form-text-input--normal"))
                              :on-blur       (event->value (fn [value]
                                                               (swap! local-state assoc
                                                                      :focused? false
                                                                      :value (trimmed-or-empty-value value))
                                                               (on-change (trimmed-or-empty-value value))
                                                               (textual-field-blur field-descriptor)))
                              :on-change    (fn [evt]
                                              (let [value (-> evt .-target .-value)]
                                                (if (changed-in-background? evt)
                                                  (let [trimmed (trimmed-or-empty-value value)]
                                                    (swap! local-state assoc
                                                           :focused? false
                                                           :value trimmed)
                                                    (on-change trimmed)
                                                    (textual-field-blur field-descriptor))
                                                  (do
                                                    (swap! local-state assoc
                                                           :focused? true
                                                           :value value)
                                                    (on-change value)))))
                              :required      (is-required-field? field-descriptor)
                              :aria-invalid  (not (:valid answer))
                              :autoComplete  (autocomplete/autocomplete-value id @virkailija?)
                              :value         value
                              :default-value (if @(subscribe [:application/cannot-view? id])
                                                 "***********"
                                                 (:value answer))
                              :on-paste      (fn [event]
                                                 (.preventDefault event))
                              :data-test-id  "email-input"}
                              (validation-error-describedby
                               form-field-id
                              (some-> answer
                                      :errors
                                      first
                                      :email-main-error))
                             (when @(subscribe [:application/cannot-edit? id])
                                   {:disabled true}))]
                     [validation-error form-field-id
                      (some-> answer
                              :errors
                              first
                              :email-main-error)]
                     (let [id              :verify-email
                           verify-error-id "verify-email"
                           verify-errors   (concat
                                             (some-> answer
                                                     :errors
                                                     first
                                                     :email-verify-error)
                                             (some-> answer
                                                     :errors
                                                     first
                                                     :email-has-applied-error))
                           get-verify-value (fn []
                                              (cond cannot-view?
                                                         "***********"
                                                         (:focused-verify? @local-state)
                                                         (:value-verify @local-state)
                                                         :else
                                                         (:verify answer)))

                           ]
                          [:div.application__form-field
                           [:label.application__form-field-label.label.application__form-field-label--verify-email
                            {:id  "application-form-field-label-verify-email"
                             :for id}
                            [:span text-verify [:span.application__form-field-label.application__form-field-label--required (required-hint field-descriptor lang)]]]
                           [:input.application__form-text-input
                            (merge {:id           id
                                    :type         "text"
                                    :required     true
                                    :on-blur      (fn [_]
                                                    (swap! local-state assoc
                                                           :focused-verify? false)
                                                    (email-verify-field-change field-descriptor (:value answer)
                                                                               (trimmed-or-empty-value (get-verify-value))))

                                    :on-paste     (fn [event]
                                                    (.preventDefault event))
                                    :on-change    (event->value (fn [value]
                                                                  (swap! local-state assoc
                                                                         :focused-verify? true
                                                                         :value-verify value)
                                                                  (email-verify-field-change field-descriptor (:value answer) (get-verify-value))))
                                    :value        (get-verify-value)
                                    :class        (str size-class
                                                       (if show-error?
                                                         " application__form-field-error"
                                                         " application__form-text-input--normal"))
                                    :aria-invalid (not (:valid answer))
                                    :autoComplete autocomplete/autocomplete-off
                                    :data-test-id "verify-email-input"}
                                   (validation-error-describedby
                                     verify-error-id
                                     verify-errors))]
                           [validation-error verify-error-id verify-errors]])]))))

(defn- options-satisfying-condition [field-descriptor answer-value options]
  (filter (option-visibility/visibility-checker field-descriptor answer-value) options))

(defn- get-visible-followups [field-descriptor answer-value options]
  (->> options
       (options-satisfying-condition field-descriptor answer-value)
       (map :followups)
       flatten
       (filterv #(deref (subscribe [:application/visible? (keyword (:id %))])))))

(defn- text-field-followups-container [field-descriptor options answer-value question-group-idx]
  (let [followups (get-visible-followups field-descriptor answer-value options)]
    (when (not-empty followups)
      (into [:div.application__form-multi-choice-followups-container.animated.fadeIn
             {:data-test-id "tekstikenttä-lisäkysymykset"}]
            (for [followup followups]
              ^{:key (:id followup)}
              [render-field followup question-group-idx])))))

(defn text-field [field-descriptor _]
  (let [id           (keyword (:id field-descriptor))
        size         (get-in field-descriptor [:params :size])
        size-class   (text-field-size->class size)
        languages    (subscribe [:application/default-languages])
        disabled?    (subscribe [:application/disabled? id])
        cannot-view? (subscribe [:application/cannot-view? id])
        cannot-edit? (subscribe [:application/cannot-edit? id])
        virkailija?  (subscribe [:application/virkailija?])
        local-state  (r/atom {:focused? false :value nil})]
    (fn [field-descriptor idx]
      (let [languages        @languages
            disabled?        @disabled?
            {:keys [value
                    valid
                    errors
                    locked]} @(subscribe [:application/answer id idx nil])
            options          @(subscribe [:application/visible-options field-descriptor])
            cannot-view?     @cannot-view?
            cannot-edit?     @cannot-edit?
            show-error?      @(subscribe [:application/show-validation-error-class? id idx nil])
            on-change        (if idx
                               (partial multi-value-field-change field-descriptor idx)
                               (partial textual-field-change field-descriptor))
            on-blur          (fn [_]
                               (textual-field-blur field-descriptor)
                               (when (seq (:section-visibility-conditions field-descriptor))
                                 (handle-section-visibility-on-blur field-descriptor (get @local-state :value))))
            form-field-id    (application-field/form-field-id field-descriptor idx)
            data-test-id     (if (some #{id} [:first-name
                                              :preferred-name
                                              :last-name
                                              :ssn
                                              :phone
                                              :address
                                              :postal-code
                                              :postal-office])
                               (-> id
                                   name
                                   (str "-input"))
                               "tekstikenttä-input")]
        [:div.application__form-field
         [form-field-label-component/form-field-label field-descriptor form-field-id]
         (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
           [hakukohde-names-component/question-hakukohde-names field-descriptor])
         [:div.application__form-text-input-info-text
          [info-text-component/info-text field-descriptor]]

         [:div.application__input-container
          (when locked
            [:div.application__lock-icon-container
             [icons/icon-lock-closed]])
          [:input.application__form-text-input
           (merge {:id           form-field-id
                   :type         "text"
                   :placeholder  (when-let [input-hint (-> field-descriptor :params :placeholder)]
                                   (util/non-blank-val input-hint languages))
                   :class        (str size-class
                                      (if show-error?
                                        " application__form-field-error"
                                        " application__form-text-input--normal"))
                   :on-blur      (fn [evt]
                                   (swap! local-state assoc
                                          :focused? false
                                          :value (trimmed-or-empty-value value))
                                   (on-change (trimmed-or-empty-value value))
                                   (on-blur evt))
                   :on-change    (fn [evt]
                                   (let [value (-> evt .-target .-value)]
                                     (if (changed-in-background? evt)
                                       (let [trimmed (trimmed-or-empty-value value)]
                                         (swap! local-state assoc
                                                :focused? false
                                                :value trimmed)
                                         (on-change trimmed)
                                         (on-blur evt))
                                       (do
                                         (swap! local-state assoc
                                                :focused? true
                                                :value value)
                                         (on-change value)))))
                   :required     (is-required-field? field-descriptor)
                   :aria-invalid (not valid)
                   :tab-index    "0"
                   :autoComplete (autocomplete/autocomplete-value id @virkailija?)
                   :value        (cond cannot-view?
                                       "***********"
                                       (:focused? @local-state)
                                       (:value @local-state)
                                       :else
                                       value)
                  :data-test-id data-test-id}
                 (validation-error-describedby
                   form-field-id
                   (some-> errors ;palautuu map jossa validaattorin id on avain ja varsinainen errorsetti arvot
                           first ;tiedetään että validaattorin palauttamassa mapissa on vain 1 avain
                           vals ;mapin arvot listana (jonka koko 1)
                           first))
                  (when (or disabled? cannot-edit? locked)
                    {:disabled true}))]]

         [validation-error form-field-id
          (some-> errors ;palautuu map jossa validaattorin id on avain ja varsinainen errorsetti arvot
                  first ;tiedetään että validaattorin palauttamassa mapissa on vain 1 avain
                  vals ;mapin arvot listana (jonka koko 1)
                  first)] ;kaivettava listan sisältä se varsinainen errors-vector
         (when (not (or (string/blank? value)
                        show-error?))
           [text-field-followups-container field-descriptor options value idx])]))))

(defn- repeatable-text-field-row
  [{:keys [field-descriptor]}]
  (let [id           (keyword (:id field-descriptor))
        size-class   (text-field-size->class (get-in field-descriptor [:params :size]))
        cannot-edit? (subscribe [:application/cannot-edit? id])
        local-state  (r/atom {:focused? false :value nil})]
    (fn [{:keys [field-descriptor field-label-id last? question-group-idx repeatable-idx]}]
      (let [padded?                      (or (zero? repeatable-idx) last?)
            first-is-empty?              (empty? (:value @(subscribe [:application/answer id question-group-idx 0])))
            {:keys [value
                    valid]} @(subscribe [:application/answer id question-group-idx repeatable-idx])
            show-validation-error-class? @(subscribe [:application/show-validation-error-class? id question-group-idx repeatable-idx])
            cannot-edit?                 @cannot-edit?
            remove-field                 (fn [_]
                                           (swap! local-state assoc
                                                  :focused? false)
                                           (dispatch [:application/remove-repeatable-application-field-value
                                                      field-descriptor
                                                      question-group-idx
                                                      repeatable-idx]))
            on-blur                      (fn [evt]
                                           (let [value (-> evt .-target .-value)
                                                 trimmed-value (trimmed-or-empty-value value)]
                                             (swap! local-state assoc
                                                    :focused? false
                                                    :value trimmed-value)
                                             (cond
                                               (and (string/blank? trimmed-value) (not last?))
                                               (dispatch [:application/remove-repeatable-application-field-value
                                                          field-descriptor
                                                          question-group-idx
                                                          repeatable-idx])

                                               (not (string/blank? trimmed-value))
                                               (dispatch [:application/set-repeatable-application-field
                                                          field-descriptor
                                                          question-group-idx
                                                          repeatable-idx
                                                          trimmed-value]))))
            on-change                    (fn [evt]
                                           (let [value (-> evt .-target .-value)]
                                             (swap! local-state assoc
                                                    :focused? true
                                                    :value value)
                                             (dispatch [:application/set-repeatable-application-field
                                                        field-descriptor
                                                        question-group-idx
                                                        repeatable-idx
                                                        value])))
            lang                         @(subscribe [:application/form-language])]
        [:div.application__form-repeatable-text-wrap
         {:class (when padded? "application__form-repeatable-text-wrap--padded")}
         [:input.application__form-text-input
          {:type            "text"
           :class           (str size-class
                                 (if show-validation-error-class?
                                   " application__form-field-error"
                                   " application__form-text-input--normal")
                                 (when last?
                                   " application__form-text-input--disabled"))
           :data-test-id    (str "repeatable-text-field-" repeatable-idx)
           :value           (cond last?
                                  nil
                                  (:focused? @local-state)
                                  (:value @local-state)
                                  :else
                                  value)
           :placeholder     (when last? (tu/get-hakija-translation :add-more lang))
           :disabled        (or cannot-edit? (and last? first-is-empty?))
           :aria-invalid    (not valid)
           :aria-labelledby field-label-id
           :tab-index       "0"
           :autoComplete    autocomplete/autocomplete-off
           :on-blur         on-blur
           :on-change       on-change}]
         (when (and (not cannot-edit?) (not last?))
           [:button.application__form-repeatable-text--addremove
            {:type       "button"
             :aria-label (tu/get-hakija-translation :remove-row lang)
             :on-click   remove-field}
            [:i.zmdi.zmdi-close.zmdi-hc-lg
             {:aria-hidden true}]])]))))

(defn repeatable-text-field
  [field-descriptor idx]
  (let [id            (keyword (:id field-descriptor))
        cannot-edit?  @(subscribe [:application/cannot-edit? id])
        answer-count  @(subscribe [:application/repeatable-answer-count id idx])]
    [:div.application__form-field
     [generic-label-component/generic-label field-descriptor idx]
     (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
       [hakukohde-names-component/question-hakukohde-names field-descriptor])
     [:div.application__form-text-input-info-text
      [info-text-component/info-text field-descriptor]]
     (doall
       (map (fn [repeatable-idx]
              ^{:key (str id "-" repeatable-idx)}
              [repeatable-text-field-row
               {:field-descriptor   field-descriptor
                :field-label-id     (generic-label-component/id-for-label field-descriptor idx)
                :last?              (= repeatable-idx answer-count)
                :question-group-idx idx
                :repeatable-idx     repeatable-idx}])
            (range (if cannot-edit?
                     answer-count
                     (inc answer-count)))))]))

(defn- text-area-size->class [size]
  (match size
         "S" "application__form-text-area__size-small"
         "M" "application__form-text-area__size-medium"
         "L" "application__form-text-area__size-large"
         :else "application__form-text-area__size-medium"))

(defn- parse-max-length [field]
  (let [max-length (-> field :params :max-length)]
    (when-not (or (empty? max-length) (= "0" max-length))
      max-length)))

(defn text-area [field-descriptor _]
  (let [id           (keyword (:id field-descriptor))
        size         (-> field-descriptor :params :size)
        size-class   (text-area-size->class size)
        max-length   (parse-max-length field-descriptor)
        cannot-view? (subscribe [:application/cannot-view? id])
        cannot-edit? (subscribe [:application/cannot-edit? id])
        local-state  (r/atom {:focused? false :value nil})]
    (fn [field-descriptor idx]
      (let [{:keys [value
                    valid]} @(subscribe [:application/answer id idx nil])
            form-field-id   (application-field/form-field-id field-descriptor idx)
            cannot-view?    @cannot-view?
            cannot-edit?    @cannot-edit?
            on-change       (if idx
                              (partial multi-value-field-change field-descriptor idx)
                              (partial textual-field-change field-descriptor))]
        [:div.application__form-field
         [form-field-label-component/form-field-label field-descriptor form-field-id]
         (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
           [hakukohde-names-component/question-hakukohde-names field-descriptor])
         [:div.application__form-text-area-info-text
          [info-text-component/info-text field-descriptor]]
         [:textarea.application__form-text-input.application__form-text-area
          (merge {:id           form-field-id
                  :class        size-class
                  :maxLength    max-length
                  :value        (cond cannot-view? "***********"
                                      (:focused? @local-state) (:value @local-state)
                                      :else value)
                  :on-blur      (fn [_]
                                  (swap! local-state assoc
                                         :focused? false
                                         :value (trimmed-or-empty-value value))
                                  (on-change (trimmed-or-empty-value value)))
                  :on-change    (event->value (fn [value]
                                                (swap! local-state assoc
                                                       :focused? true
                                                       :value value)
                                                (on-change value)))
                  :required     (is-required-field? field-descriptor)
                  :aria-invalid (not valid)
                  :tab-index    "0"}
                 (when cannot-edit?
                   {:disabled true}))]
         (when max-length
           [:span.application__form-textarea-max-length (str (count value) " / " max-length)])]))))

(defn wrapper-field
  [field-descriptor]
  (let [label               (util/non-blank-val (:label field-descriptor) @(subscribe [:application/default-languages]))
        person-info-module? (= "person-info" (:module field-descriptor))
        logged-in?          @(subscribe [:state-query [:oppija-session :logged-in]])
        auth-type           @(subscribe [:state-query [:oppija-session :auth-type]])
        lang                @(subscribe [:application/form-language])]
    [:div.application__wrapper-element
     [:div.application__wrapper-heading
      [:h2 label]
      [scroll-to-anchor field-descriptor]]
     (into [:div.application__wrapper-contents
            (when (and person-info-module? logged-in?)
              [:div.application__person-info-module-ht-info-wrapper
               [:div.application__person-info-module-ht-info-contents
                [:i.zmdi.zmdi-info-outline]
                (cond (= auth-type constants/auth-type-strong)
                      [:p.application__person-info-module-ht-info-text
                       (tu/get-hakija-translation :ht-person-info-module-top-text lang)
                       [:a {:href (tu/get-hakija-translation :ht-person-info-module-top-text-link-url lang)
                            :target "_blank"
                            :rel    "noopener noreferrer"}
                        (tu/get-hakija-translation :ht-person-info-module-top-text-link-text lang)
                        [link-component/new-tab-hint lang]]]
                      (= auth-type constants/auth-type-eidas)
                      [:p.application__person-info-module-ht-info-text
                       (tu/get-hakija-translation :ht-person-info-module-top-text-eidas lang)])]])]
           (for [child (:children field-descriptor)
                 :when @(subscribe [:application/visible? (keyword (:id child))])]
             (if (:per-hakukohde child)
               (with-meta [render-duplicate-fields child (:children field-descriptor)] {:key (:id child)})
               (with-meta [render-field child nil] {:key (:id child)}))))]))

(defn- remove-question-group-button [field-descriptor idx]
  (let [on-mouse-over (fn [_]
                        (dispatch [:application/remove-question-group-mouse-over
                                   field-descriptor
                                   idx]))
        on-mouse-out  (fn [_]
                        (dispatch [:application/remove-question-group-mouse-out
                                   field-descriptor
                                   idx]))
        on-click      (fn [_]
                        (dispatch [:application/remove-question-group-row
                                   field-descriptor
                                   idx]))
        lang          @(subscribe [:application/form-language])]
    (fn [_ _]
      [:i.zmdi.zmdi-close.application__remove-question-group-row
       {:on-mouse-over on-mouse-over
        :on-mouse-out  on-mouse-out
        :on-click      on-click
        :aria-label    (tu/get-hakija-translation :remove-question-group-answer lang)
        :tab-index     0
        :role          "button"
        :on-key-up     #(when (a11y/is-enter-or-space? %)
                          (on-click %))}])))

(defn- question-group-row [field-descriptor idx can-remove?]
  (let [mouse-over? (subscribe [:application/mouse-over-remove-question-group-button
                                field-descriptor
                                idx])]
    [(if @mouse-over?
       :div.application__question-group-row.application__question-group-row-mouse-over
       :div.application__question-group-row)
     (into [:div.application__question-group-row-content]
           (for [child (:children field-descriptor)
                 :when @(subscribe [:application/visible? (keyword (:id child))])]
             ^{:key (str (:id child) "-" idx)}
             [render-field child idx]))
     (when can-remove?
       [remove-question-group-button field-descriptor idx])]))

(defn- nationality-question-group? [field-descriptor]
  (some #(= "nationality" (some-> (:id %) name)) (:children field-descriptor)))

(defn- add-question-group-row-button
  "Kysymysryhmän Lisää-painike. Kansalaisuusryhmän painikkeen teksti kertoo,
  mitä lisätään. Muissa ryhmissä painikkeen saavutettavaan nimeen liitetään
  ryhmän otsikko, jotta ruudunlukija kertoo, mihin ryhmään rivi lisätään."
  [field-descriptor label lang]
  (let [nationality? (nationality-question-group? field-descriptor)
        text         (tu/get-hakija-translation (if nationality? :add-nationality :add) lang)]
    [:div.application__add-question-group-row
     [:button.application__add-question-group-button
      (merge {:type     "button"
              :on-click #(dispatch [:application/add-question-group-row field-descriptor])}
             (when (and (not nationality?) (not (string/blank? label)))
               {:aria-label (str text ": " label)}))
      [:span.zmdi.zmdi-plus-circle.application__add-question-group-plus-sign
       {:aria-hidden true}]
      text]]))

(defn- generic-question-group [field-descriptor label row-count cannot-edits? lang]
  [:div.application__question-group
   (when-not (string/blank? label)
     [:h3.application__question-group-heading label])
   [scroll-to-anchor field-descriptor]
   [:div
    (doall
      (for [idx (range (or row-count 1))]
        ^{:key (str "question-group-row-" idx)}
        [question-group-row
         field-descriptor
         idx
         (and (< 1 row-count)
              (not (some deref cannot-edits?))
              (not @(subscribe [:application/question-group-row-locked? field-descriptor idx])))]))]
   (when (not (some deref cannot-edits?))
     [add-question-group-row-button field-descriptor label lang])])

(defn- tutkinto-question-group [field-descriptor label row-count cannot-edits? lang]
  [:div
   [scroll-to-anchor field-descriptor]
   [:div
    (doall
      (for [idx (range (or row-count 1))]
        ^{:key (str "question-group-row-" idx)}
        [tutkinnot/tutkinto-group label
                                  field-descriptor
                                  idx
                                  (and (< 1 row-count) (not (some deref cannot-edits?)))
                                  lang
                                  (for [child (:children field-descriptor)]
                                    ^{:key (str (:id child) "-" idx)}
                                    [render-field child idx])]))
    (when (not (some deref cannot-edits?))
      [tutkinnot/add-tutkinto-button field-descriptor lang])]])

(defn question-group [field-descriptor _]
  (let [languages     (subscribe [:application/default-languages])
        label         (util/non-blank-val (:label field-descriptor) @languages)
        row-count     @(subscribe [:application/question-group-row-count (:id field-descriptor)])
        cannot-edits? (map #(subscribe [:application/cannot-edit? (keyword (:id %))])
                           (util/flatten-form-fields (:children field-descriptor)))
        lang          @(subscribe [:application/form-language])]
    (case (:fieldType field-descriptor)
      "tutkintofieldset" (tutkinto-question-group field-descriptor label row-count cannot-edits? lang)
      (generic-question-group field-descriptor label row-count cannot-edits? lang))))


(defn row-wrapper [field-descriptor _]
  (into [:div.application__row-field-wrapper]
        (for [child (:children field-descriptor)
              :when @(subscribe [:application/visible? (keyword (:id child))])]
          ^{:key (:id child)}
          [render-field child nil])))

(defn- multi-choice-followups [followups question-group-idx]
  [:div.application__form-multi-choice-followups-outer-container
   {:tab-index 0}
   [:div.application__form-multi-choice-followups-indicator]
   (into [:div.application__form-multi-choice-followups-container.animated.fadeIn]
         (for [followup followups]
           ^{:key (:id followup)}
           [render-field followup question-group-idx]))])

(defn- multiple-choice-option [field-descriptor option _ _]
  (let [languages    (subscribe [:application/default-languages])
        label        (util/non-blank-option-label option @languages)
        value        (:value option)
        option-id    (util/component-id)
        cannot-edit? (subscribe [:application/cannot-edit? (keyword (:id field-descriptor))])]
    (fn [field-descriptor option parent-id question-group-idx]
      (let [on-change (fn [_]
                        (dispatch [:application/toggle-multiple-choice-option field-descriptor question-group-idx option]))
            checked?  (subscribe [:application/multiple-choice-option-checked? parent-id value question-group-idx])
            followups (filterv #(deref (subscribe [:application/visible? (keyword (:id %))]))
                               (:followups option))]
        [:div {:key option-id}
         [:label.application__form-checkbox
          (merge {:for option-id}
                 (when @cannot-edit? {:class "disabled"})
                 (when @checked? {:class "checked"})
                 (when (not @cannot-edit?)
                   {:tab-index 0
                    :role      "option"
                    :on-key-up #(when (a11y/is-enter-or-space? %)
                                  (on-change %))}))
          [:input.application__form-checkbox
           (merge {:id        option-id
                   :type      "checkbox"
                   :checked   @checked?
                   :value     value
                   :on-change on-change
                   :role      "option"}
                  (when @cannot-edit? {:disabled true}))]
          label]
         (when (and @checked?
                    (not-empty followups))
           (multi-choice-followups followups question-group-idx))]))))

(defn multiple-choice
  [field-descriptor _]
  (let [id        (answer-key field-descriptor)
        languages (subscribe [:application/default-languages])]
    (fn [field-descriptor idx]
      (let [options @(subscribe [:application/visible-options field-descriptor])]
        [:div.application__form-field
         [generic-label-component/generic-label field-descriptor idx]
         (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
           [hakukohde-names-component/question-hakukohde-names field-descriptor])
         [:div.application__form-text-input-info-text
          [info-text-component/info-text field-descriptor]]
         [:div.application__form-outer-checkbox-container
          {:aria-labelledby (generic-label-component/id-for-label field-descriptor idx)
           :aria-invalid    (not (:valid @(subscribe [:application/answer id idx nil])))
           :role            "listbox"}
          (doall
            (map-indexed (fn [option-idx option]
                           ^{:key (str "multiple-choice-" (:id field-descriptor) "-" option-idx "-" (:value option) (when idx (str "-" idx)))}
                           [multiple-choice-option field-descriptor option id idx])
                         (cond->> options
                                  (and (some? (:koodisto-source field-descriptor))
                                       (not (:koodisto-ordered-by-user field-descriptor)))
                                  (sort-by #(util/non-blank-option-label % @languages)))))]]))))

(defn- single-choice-option [option parent-id field-descriptor question-group-idx languages _ _]
  (let [cannot-edit?   (subscribe [:application/cannot-edit? (keyword (:id field-descriptor))])
        label          (util/non-blank-val (:label option) @languages)
        uncertain?     (subscribe [:application/selection-over-network-uncertain?])
        option-value   (:value option)
        option-id      (str (:id field-descriptor) "-" question-group-idx "-" option-value)
        option-name    (str (:id field-descriptor) "-" (or question-group-idx "default"))
        limit-reached? (subscribe [:application/limit-reached? parent-id option-value])
        valid?         (subscribe [:application/single-choice-option-valid? parent-id question-group-idx])
        lang           (subscribe [:application/form-language])]
    (fn [option parent-id field-descriptor question-group-idx _ use-multi-choice-style? verifying?]
      (let [checked?             @(subscribe [:application/single-choice-option-checked? parent-id option-value question-group-idx])
            followups            (filterv #(deref (subscribe [:application/visible? (keyword (:id %))]))
                                          (:followups option))
            unselectable?        (and (or (not checked?)
                                          (not @valid?))
                                      @limit-reached?)
            disabled?            (or @cannot-edit? unselectable?)
            selection-uncertain? @uncertain?
            has-selection-limit? (:selection-limit option)
            sure-if-selected?    (or (not has-selection-limit?) (and (-> field-descriptor :params :selection-group-id) (not selection-uncertain?)))
            toggle-value-fn (fn [value]
                              (dispatch [:application/set-repeatable-application-field
                                         field-descriptor
                                         question-group-idx
                                         nil
                                         (when-not checked? value)]))]
        [:div.application__form-single-choice-button-inner-container
         {:key option-id}
         [:input
          (merge {:id        option-id
                  :type      "radio"
                  :name      option-name
                  :checked   (and (not @verifying?) (not unselectable?) sure-if-selected? checked?)
                  :value     option-value
                  :on-change #(when (.. % -target -checked)
                                (toggle-value-fn (.. % -target -value)))
                  :class     (if use-multi-choice-style?
                               "application__form-radio"
                               "application__form-single-choice-button")}
                 (when disabled? {:disabled true}))]
         [:label
          (merge {:for option-id}
                 (when disabled? {:class "disabled"}))
          (when (and @verifying? checked?)
            [:span.application__form-single-choice-button--verifying
             [:i.zmdi.zmdi-spinner.spin]])
          label
          (when unselectable?
            (str " (" (tu/get-hakija-translation :limit-reached @lang) ")"))]
         (when (and @valid? checked? (not-empty followups))
           (if use-multi-choice-style?
             (multi-choice-followups followups question-group-idx)
             [:div.application__form-single-choice-followups-indicator]))]))))

(defn- use-multi-choice-style? [single-choice-field langs]
  (or (< 3 (count (:options single-choice-field)))
      (some (fn [option]
              (let [label (util/non-blank-val (:label option) langs)]
                (< 50 (count label))))
            (:options single-choice-field))))

(defn- focus-radiogroup-after-clear
  "Tyhjennyksen jälkeen painike poistuu, joten fokus siirretään ryhmän ensimmäiseen
   valittavissa olevaan vaihtoehtoon. Jos yksikään ei ole valittavissa, fokus siirretään
   itse ryhmään, ettei se putoa sivun alkuun."
  [radiogroup-id]
  (r/after-render
    #(when-let [radiogroup (.getElementById js/document radiogroup-id)]
       (.focus (or (.querySelector radiogroup "input[type=radio]:not([disabled])")
                   radiogroup)))))

(defn- single-choice-clear-selection-button [field-descriptor idx radiogroup-id]
  (let [lang    @(subscribe [:application/form-language])
        text-id (str radiogroup-id "-clear-text")]
    [:button.application__form-single-choice-clear-button
     {:type            "button"
      ;; Nimi muodostetaan painikkeen tekstistä ja kysymyksen näkyvästä otsikosta,
      ;; jolloin se on yksilöllinen myös hakukohteittain toistetuissa kysymyksissä
      ;; ja kysymysryhmän riveillä.
      :aria-labelledby (str text-id " " (generic-label-component/id-for-label field-descriptor idx))
      :on-click        (fn [_]
                         (dispatch [:application/set-repeatable-application-field
                                    field-descriptor
                                    idx
                                    nil
                                    nil])
                         (focus-radiogroup-after-clear radiogroup-id))}
     [:i.zmdi.zmdi-close {:aria-hidden true}]
     [:span {:id text-id} (tu/get-hakija-translation :clear-selection lang)]]))

(defn single-choice-button [field-descriptor _]
  (let [button-id               (answer-key field-descriptor)
        languages               (subscribe [:application/default-languages])
        verifying?              (subscribe [:application/fetching-selection-limits? button-id])
        cannot-edit?            (subscribe [:application/cannot-edit? (keyword (:id field-descriptor))])
        selection-uncertain?    (subscribe [:application/selection-over-network-uncertain?])
        use-multi-choice-style? (use-multi-choice-style? field-descriptor @languages)]
    (fn [field-descriptor idx]
      (let [answer    @(subscribe [:application/answer button-id idx nil])
            options   @(subscribe [:application/visible-options field-descriptor])
            followups (get-visible-followups field-descriptor (:value answer) options)
            info-text (util/non-blank-val
                       (-> field-descriptor :params :info-text :label) @languages)
            info-text-id (str (application-field/form-field-id field-descriptor idx) "-info")
            radiogroup-id (str (application-field/form-field-id field-descriptor idx) "-radiogroup")
            ;; Vaihtoehto näytetään valittuna vasta, kun valintarajoituksen tarkistus on
            ;; valmis ja sen tulos varma. Painike näytetään samoin ehdoin, jottei valintaa
            ;; voi tyhjentää kesken palvelimen tarkistuksen.
            show-clear-button? (and (not (string/blank? (:value answer)))
                                    (not @cannot-edit?)
                                    (not @verifying?)
                                    (not (and (-> field-descriptor :params :selection-group-id)
                                              @selection-uncertain?)))]
        [:div.application__form-field.application__form-single-choice-button-container
         [:div.application__form-single-choice-label-row
          [generic-label-component/generic-label field-descriptor idx]
          (when show-clear-button?
            [single-choice-clear-selection-button field-descriptor idx radiogroup-id])]
         (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
           [hakukohde-names-component/question-hakukohde-names field-descriptor])
         (when info-text
           [:div.application__form-text-input-info-text
            {:id info-text-id}
            [info-text-component/info-text field-descriptor]])
         [:div.application__form-single-choice-button-outer-container
          {:id              radiogroup-id
           :tab-index       -1
           :aria-labelledby (generic-label-component/id-for-label field-descriptor idx)
           :aria-describedby (when info-text info-text-id)
           :aria-invalid    (not (:valid answer))
           :role            "radiogroup"
           :class           (when use-multi-choice-style? "application__form-single-choice-button-container--column")}
          (doall
            (map (fn [option]
                   ^{:key (str "single-choice-" (when idx (str idx "-")) (:id field-descriptor) "-" (:value option))}
                   [single-choice-option option button-id field-descriptor idx languages use-multi-choice-style? verifying?])
                 options))]
         (when (and (not use-multi-choice-style?)
                    (not-empty followups))
           (into [:div.application__form-multi-choice-followups-container.animated.fadeIn]
                 (for [followup followups]
                   ^{:key (:id followup)}
                   [render-field followup idx])))]))))

(defn- adjacent-field-input [{:keys [field-descriptor]}]
  (let [id          (keyword (:id field-descriptor))
        local-state (r/atom {:focused? false :value nil})]
    (fn [{:keys [field-descriptor labelledby question-group-idx row-idx error-field-id]}]
      (let [{:keys [value
                    valid]} @(subscribe [:application/answer id question-group-idx row-idx])
            cannot-edit?    @(subscribe [:application/cannot-edit? id])
            show-error?     @(subscribe [:application/show-validation-error-class? id question-group-idx row-idx nil])
            on-blur         (fn [_]
                              (swap! local-state assoc
                                     :focused? false
                                     :value (trimmed-or-empty-value value))
                              (dispatch [:application/set-repeatable-application-field
                                         field-descriptor
                                         question-group-idx
                                         row-idx
                                         (trimmed-or-empty-value value)]))
            on-change       (fn [evt]
                              (let [value (-> evt .-target .-value)]
                                (swap! local-state assoc
                                       :focused? true
                                       :value value)
                                (dispatch [:application/set-repeatable-application-field
                                           field-descriptor
                                           question-group-idx
                                           row-idx
                                           value])))]
        [:input.application__form-text-input
         {:class           (if show-error?
                             " application__form-field-error"
                             " application__form-text-input--normal")
          :id              (str id "-" row-idx)
          :type            "text"
          :value           (if (:focused? @local-state)
                             (:value @local-state)
                             value)
          :on-blur         on-blur
          :on-change       on-change
          :disabled        cannot-edit?
          :aria-invalid    (not valid)
          :aria-describedby (when (not valid) (validation-error-id error-field-id))
          :aria-labelledby labelledby
          :tab-index       "0"
          :autoComplete    autocomplete/autocomplete-off}]))))

(defn- validation-error-for-validator [{:keys [field-descriptor error-field-id]} validator-keyword]
  (let [id             (keyword (:id field-descriptor))
        validator-name validator-keyword]
    (fn []
      (let [{:keys [errors]} @(subscribe [:application/answer id])]
        [validation-error error-field-id
         (some-> errors
                 first
                 validator-name)]))))

(defn adjacent-text-fields [field-descriptor _]
  (let [cannot-edits? (map #(subscribe [:application/cannot-edit? (keyword (:id %))])
                           (util/flatten-form-fields (:children field-descriptor)))]
    (fn [field-descriptor question-group-idx]
      (let [row-amount      (subscribe [:application/adjacent-field-row-amount field-descriptor question-group-idx])
            remove-on-click (fn remove-adjacent-text-field [event]
                              (let [row-idx (int (.getAttribute (.-currentTarget event) "data-row-idx"))]
                                (.preventDefault event)
                                (dispatch [:application/remove-adjacent-field
                                           field-descriptor
                                           question-group-idx
                                           row-idx])))
            add-on-click    (fn add-adjacent-text-field [event]
                              (.preventDefault event)
                              (dispatch [:application/add-adjacent-fields
                                         field-descriptor
                                         question-group-idx]))
            lang            @(subscribe [:application/form-language])
            header-label-id (generic-label-component/id-for-label field-descriptor question-group-idx)]
        [:div.application__form-field
         [generic-label-component/generic-label field-descriptor question-group-idx]
         (when (belongs-to-hakukohde-or-ryhma? field-descriptor)
           [hakukohde-names-component/question-hakukohde-names field-descriptor])
         [info-text-component/info-text field-descriptor]
         [:div
          (->> (range @row-amount)
               (map (fn adjacent-text-fields-row [row-idx]
                      ^{:key (str "adjacent-fields-" row-idx)}
                      [:div.application__form-adjacent-text-fields-wrapper
                       (map-indexed (fn adjacent-text-fields-column [col-idx child]
                                      (let [key            (str "adjacent-field-" row-idx "-" col-idx)
                                            field-label-id (generic-label-component/id-for-label child
                                                                                                 question-group-idx)
                                            error-field-id (str (:id child) "-" row-idx "-email-simple")]
                                        ^{:key key}
                                        [:div.application__form-adjacent-row
                                         [:div (when-not (= row-idx 0)
                                                 {:class "application__form-adjacent-row--mobile-only"})
                                          [generic-label-component/generic-label child question-group-idx]]
                                         [adjacent-field-input
                                          {:field-descriptor   child
                                           :labelledby         (str header-label-id " " field-label-id)
                                           :question-group-idx question-group-idx
                                           :row-idx            row-idx
                                           :error-field-id     error-field-id}]
                                         [validation-error-for-validator {:field-descriptor child :error-field-id error-field-id} :email-simple]])) ;tässä komponentissa toistaiseksi validoidaan vain huoltajan sähköposti
                                    (:children field-descriptor))
                       (when (and (pos? row-idx) (not (some deref cannot-edits?)))
                         [:button.a-button
                          {:type        "button"
                           :data-row-idx row-idx
                           :aria-label (tu/get-hakija-translation :remove-row lang)
                           :on-click     remove-on-click}
                          [:span.application__form-adjacent-row--mobile-only (tu/get-hakija-translation :remove-row lang)]
                          [:i.application__form-adjacent-row--desktop-only.i.zmdi.zmdi-close.zmdi-hc-lg
                           {:aria-hidden true}]])]))
               doall)]
         (when (and (get-in field-descriptor [:params :repeatable])
                    (not (some deref cannot-edits?)))
           [:button.a-button.application__form-add-new-row
            {:type     "button"
             :on-click add-on-click}
            [:i.zmdi.zmdi-plus-square
             {:aria-hidden true}]
            (str " " (tu/get-hakija-translation :add-row lang))])]))))

(defn- render-component [{:keys [field-descriptor
                                 idx]}]
  (match field-descriptor
         {:id         "email"
          :fieldClass "formField"
          :fieldType  "textField"} [email-field field-descriptor idx]
         {:fieldClass "wrapperElement"
          :fieldType  "fieldset"} [wrapper-field field-descriptor idx]
         {:fieldClass "questionGroup"
          :fieldType  "fieldset"} [question-group field-descriptor idx]
         {:fieldClass "questionGroup"
          :fieldType  "tutkintofieldset"} [question-group field-descriptor idx]
         {:fieldClass "wrapperElement"
          :fieldType  "rowcontainer"} [row-wrapper field-descriptor idx]
         {:fieldClass "wrapperElement"
          :fieldType  "tutkinnot"} [tutkinnot/tutkinnot-wrapper-field field-descriptor idx render-field]
         {:fieldClass "formField" :fieldType "textField" :params {:repeatable true}} [repeatable-text-field field-descriptor idx]
         {:fieldClass "formField" :fieldType "textField"} [text-field field-descriptor idx]
         {:fieldClass "formField" :fieldType "textArea"} [text-area field-descriptor idx]
         {:fieldClass "formField" :fieldType "dropdown"} [dropdown-component/dropdown field-descriptor idx render-field]
         {:fieldClass "formField" :fieldType "multipleChoice"} [multiple-choice field-descriptor idx]
         {:fieldClass "formField" :fieldType "singleChoice"} [single-choice-button field-descriptor idx]
         {:fieldClass "formField" :fieldType "attachment"} [attachment/attachment field-descriptor idx]
         {:fieldClass "formField" :fieldType "hakukohteet"} [hakukohde/hakukohteet-picker field-descriptor idx]
         {:fieldClass "pohjakoulutusristiriita" :fieldType "pohjakoulutusristiriita"} [pohjakoulutusristiriita/pohjakoulutusristiriita field-descriptor idx]
         {:fieldClass "infoElement"} [info-element field-descriptor idx]
         {:fieldClass "modalInfoElement"} [modal-info-element field-descriptor idx]
         {:fieldClass "wrapperElement" :fieldType "adjacentfieldset"} [adjacent-text-fields field-descriptor idx]))

(defn render-field [field-descriptor idx]
  (when (and field-descriptor (not (:duplikoitu-kysymys-hakukohde-oid field-descriptor)))
    (let [version (:version field-descriptor)
          render-fn (cond
                      (= "generic" version) generic-component/render-generic-component
                      (= "oppiaineen-arvosanat" version) arvosanat/render-arvosanat-component
                      :else render-component)
          visible?  @(subscribe [:application/visible? (keyword (:id field-descriptor))])]
      (when visible?
        [render-fn
         {:field-descriptor field-descriptor
          :idx              idx
          :render-field     render-field}]))))

(defn- render-duplicate-field [field-descriptor idx]
  (when (and field-descriptor (:duplikoitu-kysymys-hakukohde-oid field-descriptor))
    (let [visible?  @(subscribe [:application/visible? (keyword (:id field-descriptor))])]
      (when visible?
        [render-component
         {:field-descriptor field-descriptor
          :idx              idx
          :render-field     render-field}]))))

(defn- render-duplicate-fields
  [field questions]
  [:div.per-question-wrapper
   [form-field-label-component/form-field-label field (application-field/form-field-id field nil)]
   (for [duplicate-field (filter #(= (:original-question %) (:id field)) questions)]
     ^{:key (str "duplicate-" (:id duplicate-field))}
     [render-duplicate-field duplicate-field nil])])

(defn editable-fields [_]
  (r/create-class
   {:component-did-mount #(dispatch [:application/setup-window-unload])
    :reagent-render      (fn [form-data]
                           (into [:div.application__editable-content.animated.fadeIn]
                                 (for [field (:content form-data)
                                       :when @(subscribe [:application/visible? (keyword (:id field))])]
                                   ^{:key (:id field)}
                                   (if (:per-hakukohde field)
                                     [render-duplicate-fields field (:content form-data)]
                                     [render-field field nil]))))}))
