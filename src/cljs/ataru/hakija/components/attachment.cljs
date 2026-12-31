(ns ataru.hakija.components.attachment
  (:require [re-frame.core :refer [subscribe dispatch]]
            [ataru.application-common.application-field-common
             :as application-field]
            [ataru.hakija.components.question-hakukohde-names-component :as hakukohde-names-component]
            [ataru.hakija.components.generic-label-component :as generic-label-component]
            [ataru.util :as util]
            [ataru.translations.translation-util :as tu]
            [reagent.core :as r]
            [ataru.hakija.attachment-preview :as attachment-preview]
            [ataru.hakija.autocomplete :as autocomplete]
            [clojure.string]))

(defonce max-attachment-size-bytes
         (get (js->clj js/config) "attachment-file-max-size-bytes" (* 10 1024 1024)))

(defn- upload-attachment [field-descriptor question-group-idx event]
  (.preventDefault event)
  (let [file-list (or (some-> event .-dataTransfer .-files)
                      (.. event -target -files))
        files     (->> (.-length file-list)
                       (range)
                       (map #(.item file-list %)))]
    (dispatch [:application/add-attachments field-descriptor question-group-idx files])))

(defn- deadline-info [deadline]
  (let [lang @(subscribe [:application/form-language])]
    [:div.application__form-upload-attachment--deadline
     (str (tu/get-hakija-translation :deadline-in lang) " " deadline)]))

(defn- attachment-upload [field-descriptor component-id attachment-count question-group-idx]
  (let [id (str component-id (when question-group-idx (str "-" question-group-idx)) "-upload-button")
        lang @(subscribe [:application/form-language])]
    [:div.application__form-upload-attachment-container
     [:input.application__form-upload-input.visually-hidden
      {:id           id
       :type         "file"
       :multiple     "multiple"
       :key          (str "upload-button-" component-id "-" attachment-count)
       :on-change    (partial upload-attachment field-descriptor question-group-idx)
       :required     (application-field/is-required-field? field-descriptor)
       :aria-invalid (not (:valid @(subscribe [:application/answer id question-group-idx nil])))
       :autoComplete autocomplete/autocomplete-off}]
     [:label.application__form-upload-label
      {:for id}
      [:i.zmdi.zmdi-cloud-upload.application__form-upload-icon]
      [:span.application__form-upload-button-add-text (tu/get-hakija-translation :add-attachment lang)]]
     [:span.application__form-upload-button-info
      [:div
       (tu/get-hakija-translation :file-size-info lang (util/size-bytes->str max-attachment-size-bytes))]
      (when-let [deadline @(subscribe [:application/attachment-deadline field-descriptor])]
        (deadline-info deadline))]]))

(def ^:private icon-paths
  ; Google Material Symbols (Apache 2.0), Outlined, paksuus 300, 24 px
  {:visibility "M480.09-336.92q67.99 0 115.49-47.59t47.5-115.58q0-67.99-47.59-115.49t-115.58-47.5q-67.99 0-115.49 47.59t-47.5 115.58q0 67.99 47.59 115.49t115.58 47.5ZM480-392q-45 0-76.5-31.5T372-500q0-45 31.5-76.5T480-608q45 0 76.5 31.5T588-500q0 45-31.5 76.5T480-392Zm.05 172q-137.97 0-251.43-76.12Q115.16-372.23 61.54-500q53.62-127.77 167.02-203.88Q341.97-780 479.95-780q137.97 0 251.43 76.12Q844.84-627.77 898.46-500q-53.62 127.77-167.02 203.88Q618.03-220 480.05-220ZM480-500Zm0 220q113 0 207.5-59.5T832-500q-50-101-144.5-160.5T480-720q-113 0-207.5 59.5T128-500q50 101 144.5 160.5T480-280Z"
   :download   "M480-328.46 309.23-499.23l42.16-43.38L450-444v-336h60v336l98.61-98.61 42.16 43.38L480-328.46ZM252.31-180Q222-180 201-201q-21-21-21-51.31v-108.46h60v108.46q0 4.62 3.85 8.46 3.84 3.85 8.46 3.85h455.38q4.62 0 8.46-3.85 3.85-3.84 3.85-8.46v-108.46h60v108.46Q780-222 759-201q-21 21-51.31 21H252.31Z"
   :delete     "M292.31-140q-29.92 0-51.12-21.19Q220-182.39 220-212.31V-720h-40v-60h180v-35.38h240V-780h180v60h-40v507.69Q740-182 719-161q-21 21-51.31 21H292.31ZM680-720H280v507.69q0 5.39 3.46 8.85t8.85 3.46h375.38q4.62 0 8.46-3.85 3.85-3.84 3.85-8.46V-720ZM376.16-280h59.99v-360h-59.99v360Zm147.69 0h59.99v-360h-59.99v360ZM280-720v520-520Z"})

(defn- icon [kind]
  [:svg.application__attachment-action-icon
   {:xmlns       "http://www.w3.org/2000/svg"
    :viewBox     "0 -960 960 960"
    :width       24
    :height      24
    :aria-hidden "true"
    :focusable   "false"}
   [:path {:d (icon-paths kind)}]])

(defn- attachment-action
  "Kuvakepainike liiterivillä. Painikkeen selite näytetään työkaluvihjeenä, kun hiiri
   on painikkeen tai vihjeen päällä tai painike saa näppäimistöfokuksen. Esc piilottaa
   vihjeen. Ruudunlukija lukee painikkeen nimen aria-labelista, joten vihje on piilotettu
   siltä. Uuteen välilehteen avautuvan toiminnon vihjeessä näytetään sama uuden ikkunan
   kuvake kuin hakemuksen ohjetekstien linkeissä."
  [_ _ _ _ & _]
  (let [tooltip-hidden? (r/atom false)
        hide-on-escape  (fn [event]
                          (when (= "Escape" (.-key event))
                            (reset! tooltip-hidden? true)))]
    (r/create-class
      {:component-will-unmount
       #(.removeEventListener js/document "keydown" hide-on-escape)
       :reagent-render
       (fn [element attrs label kind & [{:keys [opens-in-new-tab?]}]]
         [:span.application__attachment-action
          {:class          (when @tooltip-hidden? "application__attachment-action--tooltip-hidden")
           :on-mouse-enter #(.addEventListener js/document "keydown" hide-on-escape)
           :on-mouse-leave (fn [_]
                             (.removeEventListener js/document "keydown" hide-on-escape)
                             (reset! tooltip-hidden? false))}
          [element
           (merge {:aria-label label}
                  attrs
                  {:class       "application__attachment-action-button"
                   :on-key-down hide-on-escape
                   :on-blur     #(reset! tooltip-hidden? false)})
           [icon kind]]
          [:span.application__attachment-action-tooltip
           {:aria-hidden "true"}
           [:span.application__attachment-action-tooltip-text
            label
            (when opens-in-new-tab?
              [:i.zmdi.zmdi-open-in-new.application__attachment-action-tooltip-new-tab
               {:aria-hidden "true"}])]]])})))

(defn- attachment-downloaded-dialog
  "Latauksen jälkeen näytettävä muistutus poistaa tiedosto yhteiskäyttöiseltä koneelta.
   Selain ei kerro sivulle, tallensiko hakija tiedoston vai peruiko hän tallennuksen,
   joten muistutus näytetään aina latauksen käynnistyttyä. Ulkoasu on sama kuin hakijan
   muilla ilmoitusmodaaleilla (OPH:n design systemin modaali)."
  [_ _]
  (let [title-id (str (gensym "attachment-downloaded-title-"))
        text-id  (str (gensym "attachment-downloaded-text-"))]
    (fn [dialog-ref lang]
      [:dialog.application__ht-notification-dialog
       {:ref              dialog-ref
        :aria-labelledby  title-id
        :aria-describedby text-id}
       [:h2.application__ht-notification-title
        {:id        title-id
         :tab-index -1}
        (tu/get-hakija-translation :attachment-downloaded-title lang)]
       [:form {:method "dialog"}
        [:button.application__ht-notification-close
         {:aria-label (tu/get-hakija-translation :close lang)
          :title      (tu/get-hakija-translation :close lang)}
         [:i.material-icons-outlined {:aria-hidden "true"} "close"]]]
       [:p.application__ht-notification-main-text
        {:id text-id}
        (tu/get-hakija-translation :attachment-downloaded-notice lang)]
       [:form.application__ht-notification-buttons {:method "dialog"}
        [:button.application__ht-notification-button
         (tu/get-hakija-translation :close lang)]]])))

(defn- show-downloaded-dialog [dialog]
  (when (and dialog (not (.-open dialog)))
    (.showModal dialog)
    ; Fokus otsikkoon, jotta Sulje-painike ei saa fokusrengasta hiirellä avattaessa
    ; ja ruudunlukija aloittaa otsikosta.
    (some-> (.querySelector dialog "h2") .focus)))

(defn- attachment-filename
  [id question-group-idx attachment-idx show-size? & [filename-id]]
  (let [file @(subscribe [:application/answer
                          id
                          question-group-idx
                          attachment-idx])]
    [:div {:id filename-id}
     [:span.application__form-attachment-filename
      (:filename file)]
     (when (and (some? (:size file)) show-size?)
       [:span (str " (" (util/size-bytes->str (:size file)) ")")])]))

(defn- saved-attachment-preview-action
  "Esikatselupainike aiemmin tallennetulle liitteelle. Välilehti avataan heti painettaessa,
   koska selaimet estävät sen avaamisen myöhemmin, kun tiedosto on haettu. Jos haettua
   tiedostoa ei voikaan esikatsella, se ladataan koneelle. Haun aikana painike ei tee
   mitään."
  [field-descriptor file filename-id lang on-downloaded]
  [attachment-action :button
   {:type             "button"
    :aria-label       (str (tu/get-hakija-translation :attachment-action-preview lang) " "
                           (tu/get-hakija-translation :opens-in-new-tab lang))
    :aria-describedby filename-id
    :aria-disabled    (boolean (:fetching? file))
    :on-click         (fn [_]
                        (when-not (:fetching? file)
                          (dispatch [:application/open-saved-attachment
                                     field-descriptor
                                     (:value file)
                                     {:mode           :preview
                                      :preview-window (js/window.open "" "_blank")
                                      :on-downloaded  on-downloaded}])))}
   (tu/get-hakija-translation :attachment-action-preview lang)
   :visibility
   {:opens-in-new-tab? true}])

(defn- saved-attachment-download-action
  [field-descriptor file filename-id lang on-downloaded]
  [attachment-action :button
   {:type             "button"
    :aria-describedby filename-id
    :aria-disabled    (boolean (:fetching? file))
    :on-click         (fn [_]
                        (when-not (:fetching? file)
                          (dispatch [:application/open-saved-attachment
                                     field-descriptor
                                     (:value file)
                                     {:mode          :download
                                      :on-downloaded on-downloaded}])))}
   (tu/get-hakija-translation :attachment-action-download lang)
   :download])

(defn- attachment-file
  "Lisätyn liitteen rivi. Hakija voi esikatsella ja ladata liitteen ennen hakemuksen
   lähettämistä sekä poistaa sen. Muokkaustilassa kyseisellä muokkauskerralla lisätyillä
   liitteillä on selaimen muistissa oleva kopio. Aiemmin tallennetut liitteet voi
   esikatsella ja ladata vain vahvasti tai eIDAS-tunnistautuneen hakijan istunnolla,
   jolloin tiedosto haetaan painettaessa. Poistoa vahvistettaessa rivin muut toiminnot
   piilotetaan."
  [_ _ _ _ _]
  (let [confirm?        (r/atom false)
        focus-remove?   (atom false)
        download-dialog (atom nil)
        dialog-ref      #(reset! download-dialog %)
        filename-id     (str (gensym "attachment-filename-"))
        focus-on-mount  #(some-> % .focus)
        remove-ref      (fn [el]
                          (when (and el @focus-remove?)
                            (reset! focus-remove? false)
                            (.focus el)))]
    (fn [field-descriptor component-id question-group-idx attachment-idx error?]
      (let [file         @(subscribe [:application/answer component-id question-group-idx attachment-idx])
            lang         @(subscribe [:application/form-language])
            cannot-edit? @(subscribe [:application/cannot-edit? (keyword (:id field-descriptor))])
            ready?       (= :ready (:status file))
            ; Palvelin antaa ladattavaksi vain virustarkistuksen läpäisseen liitteen.
            saved?       (and ready? (some? (:value file)) (nil? (:local-id file))
                              (= "done" (:virus-scan-status file))
                              @(subscribe [:application/saved-attachments-openable?]))
            object-url   (when (and ready? (not saved?)) (:object-url file))
            previewable? (if (contains? file :previewable?)
                           (:previewable? file)
                           (attachment-preview/previewable-content-type? (:content-type file)))
            on-downloaded #(show-downloaded-dialog @download-dialog)]
        [:div.application__form-attachment-list-item-container
         [:div.application__form-attachment-list-item-sub-container.application__form-attachment-filename-container
          {:class (if error?
                    "application__form-attachment-filename-container__error"
                    "application__form-attachment-filename-container__success")}
          [attachment-filename component-id question-group-idx attachment-idx true filename-id]]
         (when error?
           [:div.application__form-attachment-list-item-sub-container.application__form-attachment-error-container
            (doall
              (map-indexed (fn [i [error params]]
                             ^{:key (str "attachment-error-" i)}
                             [:span.application__form-attachment-error
                              (tu/get-hakija-translation error lang params)])
                           (:errors file)))])
         ; Tarkistusmerkki ja toiminnot samassa säiliössä, jotta ne pysyvät samalla
         ; rivillä myös kapealla näytöllä, jossa rivin osat pinotaan allekkain.
         [:div.application__form-attachment-list-item-sub-container.application__form-attachment-status
          (when-not (or error? @confirm?)
            [:div.application__form-attachment-check-mark-container
             [:i.zmdi.zmdi-check.application__form-attachment-check-mark]])
          (if @confirm?
            [:div.application__form-attachment-remove-button-container
             [:button.application__form-attachment-remove-button
              {:type     "button"
               :on-click (fn [_]
                           (reset! focus-remove? true)
                           (reset! confirm? false))}
              (tu/get-hakija-translation :cancel-remove lang)]
             ; Fokus siirtyy vahvistukseen, jotta näppäimistön käyttäjä voi jatkaa poistoa suoraan.
             [:button.application__form-attachment-remove-button.application__form-attachment-remove-button__confirm
              {:type     "button"
               :ref      focus-on-mount
               :on-click (fn [_]
                           (reset! confirm? false)
                           (dispatch [:application/remove-attachment
                                      field-descriptor
                                      question-group-idx
                                      attachment-idx]))}
              (tu/get-hakija-translation :confirm-remove lang)]]
            [:div.application__form-attachment-actions
             (when (and saved? previewable?)
               [saved-attachment-preview-action field-descriptor file filename-id lang on-downloaded])
             (when saved?
               [saved-attachment-download-action field-descriptor file filename-id lang on-downloaded])
             (when (and object-url (:previewable? file))
               [attachment-action :a
                {:href             object-url
                 :target           "_blank"
                 :rel              "noopener noreferrer"
                 :aria-label       (str (tu/get-hakija-translation :attachment-action-preview lang) " "
                                        (tu/get-hakija-translation :opens-in-new-tab lang))
                 :aria-describedby filename-id}
                (tu/get-hakija-translation :attachment-action-preview lang)
                :visibility
                {:opens-in-new-tab? true}])
             (when object-url
               [attachment-action :a
                {:href             object-url
                 :download         (:filename file)
                 :aria-describedby filename-id
                 :on-click         (fn [_]
                                     ; Modaali avataan vasta, kun selain on käynnistänyt latauksen.
                                     (js/setTimeout on-downloaded 0))}
                (tu/get-hakija-translation :attachment-action-download lang)
                :download])
             (when-not cannot-edit?
               [attachment-action :button
                {:type             "button"
                 :ref              remove-ref
                 :aria-describedby filename-id
                 :on-click         #(reset! confirm? true)}
                (tu/get-hakija-translation :attachment-action-remove lang)
                :delete])])]
         (when (and saved? (:fetch-failed? file))
           [:div.application__form-attachment-list-item-sub-container.application__form-attachment-error-container
            {:role "alert"}
            [:span.application__form-attachment-error
             (tu/get-hakija-translation :attachment-open-failed lang)]])
         (when (or object-url saved?)
           [attachment-downloaded-dialog dialog-ref lang])]))))

(defn- cancel-attachment-upload-button
  [_ _]
  (let [confirm? (r/atom false)
        lang     (subscribe [:application/form-language])]
    (fn [field-descriptor upload-id]
      [:div.application__form-attachment-remove-button-container
       [:button.application__form-attachment-remove-button
        {:on-click #(swap! confirm? not)}
        (if @confirm?
          (tu/get-hakija-translation :cancel-cancel-upload @lang)
          (tu/get-hakija-translation :cancel-upload @lang))]
       (when @confirm?
         [:button.application__form-attachment-remove-button.application__form-attachment-remove-button__confirm
          {:on-click (fn [_]
                       (reset! confirm? false)
                       (dispatch [:application/cancel-attachment-upload
                                  field-descriptor
                                  upload-id]))}
          (tu/get-hakija-translation :confirm-cancel-upload @lang)])])))

(defn- attachment-view-file [field-descriptor component-id question-group-idx attachment-idx]
  [attachment-file field-descriptor component-id question-group-idx attachment-idx false])

(defn- attachment-view-file-error [field-descriptor component-id question-group-idx attachment-idx]
  [attachment-file field-descriptor component-id question-group-idx attachment-idx true])

(defn- attachment-deleting-file [_ component-id question-group-idx attachment-idx]
  [:div.application__form-attachment-list-item-container
   [:div.application__form-attachment-list-item-sub-container.application__form-attachment-filename-container
    [attachment-filename component-id question-group-idx attachment-idx true]]])

(defn- attachment-uploading-file
  [field-descriptor component-id question-group-idx attachment-idx]
  (let [attachment       @(subscribe [:application/answer component-id question-group-idx attachment-idx])
        size             (:size attachment)
        uploaded-size    (:uploaded-size attachment)
        upload-complete? (<= size uploaded-size)
        percent          (int (* 100 (/ uploaded-size size)))
        lang             @(subscribe [:application/form-language])]
    [:div.application__form-attachment-list-item-container
     [:div.application__form-attachment-list-item-sub-container.application__form-attachment-filename-container
      [attachment-filename component-id question-group-idx attachment-idx false]]
     [:div.application__form-attachment-list-item-sub-container.application__form-attachment-uploading-container
      [:i.zmdi.zmdi-spinner.application__form-upload-uploading-spinner]
      [:span (str (tu/get-hakija-translation
                    (if upload-complete? :processing-file :uploading)
                    lang)
                  "... ")]
      [:span (str percent " % "
                  "(" (util/size-bytes->str uploaded-size false)
                  "/"
                  (util/size-bytes->str size) ")")]]
     [:div.application__form-attachment-list-item-sub-container
      [cancel-attachment-upload-button field-descriptor (:upload-id attachment)]]]))

(defn- attachment-row [field-descriptor component-id attachment-idx question-group-idx status]
  [:li.application__attachment-filename-list-item
   [(case status
      :ready attachment-view-file
      :error attachment-view-file-error
      :uploading attachment-uploading-file
      :deleting attachment-deleting-file)
    field-descriptor component-id question-group-idx attachment-idx]])

(defn- attachment-added-announcements
  "Ruudunlukijalle luettava ilmoitus, kun liite on lisätty. Jokainen valmis liite on alueella omana
   rivinään, joten vain uusi rivi luetaan. Sivun avautuessa jo näkyviä liitteitä ei lueta."
  [visible-attachments lang]
  [:div.visually-hidden {:role "status" :aria-atomic "false"}
   (doall (for [[_ {:keys [status value filename]}] visible-attachments
                :when (= :ready status)]
            ^{:key (str "attachment-added-" value)}
            [:p (str (tu/get-hakija-translation :attachment-added lang) " " filename)]))])

(defn attachment [{:keys [id] :as field-descriptor} question-group-idx]
  (let [languages              @(subscribe [:application/default-languages])
        text                   (util/non-blank-val (get-in field-descriptor [:params :info-text :value]) languages)
        attachments            @(subscribe [:application/attachments id question-group-idx])
        visible-attachments    @(subscribe [:application/visible-attachments id question-group-idx])
        attachment-count       (count attachments)
        lang                   @(subscribe [:application/form-language])
        application-identifier @(subscribe [:application/application-identifier])
        extra-class            (when (:original-question field-descriptor)
                                 ".application__form-field--attachment-with-address")]
    [(keyword (str "div.application__form-field" extra-class))
     [generic-label-component/generic-label field-descriptor question-group-idx]
     (when (application-field/belongs-to-hakukohde-or-ryhma? field-descriptor)
       [hakukohde-names-component/question-hakukohde-names field-descriptor :liitepyynto-for-hakukohde])
     (when-not (clojure.string/blank? text)
       [application-field/markdown-paragraph text (-> field-descriptor :params :info-text-collapse) application-identifier])
     [attachment-added-announcements visible-attachments lang]
     (when (not-empty visible-attachments)
       [:ol.application__attachment-filename-list
        (doall (map (fn [[attachment-idx attachment]]
                      ^{:key (str "attachment-" (when question-group-idx (str question-group-idx "-")) id "-" attachment-idx)}
                      [attachment-row field-descriptor id attachment-idx question-group-idx (:status attachment)])
                    visible-attachments))])
     (if (get-in field-descriptor [:params :mail-attachment?])
       [:<>
        (when-let [address @(subscribe [:application/attachment-address field-descriptor])]
          [application-field/markdown-paragraph address])
        (when-let [deadline @(subscribe [:application/attachment-deadline field-descriptor])]
          [:div.application__mail-attachment--deadline
           [deadline-info deadline]])]
       (when-not @(subscribe [:application/cannot-edit? (keyword id)])
         [attachment-upload field-descriptor id attachment-count question-group-idx]))]))

(defn- attachment-list-readonly [attachments]
  (let [visible-attachments (filter #(not= (:status %) :deleting) attachments)]
    [:div
     (map (fn [value]
            ^{:key (str "attachment-" (:value value))}
            [:ul.application__form-field-list (str (:filename value) " (" (util/size-bytes->str (:size value)) ")")])
       visible-attachments)]))

(defn attachment-readonly [field-descriptor application lang question-group-index]
  (let [answer-key (keyword (application-field/answer-key field-descriptor))
        values     (if question-group-index
                     (-> application
                       :answers
                       answer-key
                       :values
                       (nth question-group-index nil))
                     (-> application :answers answer-key :values))]
    [:div.application__form-field
     [:div.application__form-field-label
      [:span (util/from-multi-lang (:label field-descriptor) lang)
        [:span.application__form-field-label.application__form-field-label--required (application-field/required-hint field-descriptor lang)]]]
     (when-let [address @(subscribe [:application/attachment-address field-descriptor])]
       [application-field/markdown-paragraph address])
     (when-let [deadline @(subscribe [:application/attachment-deadline field-descriptor])]
       [:div.application__mail-attachment--deadline
        [deadline-info deadline]])
     [attachment-list-readonly values]]))
