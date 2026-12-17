(ns ataru.log.json-logging
  "JSON-muotoinen lokitus, yksi JSON-olio per rivi. Käytössä palveluiden (hakija, virkailija)
  sovelluslokissa (ataru.timbre-config) ja ovara-eräajossa (ataru.siirtotiedosto-app); molempien loki
  päätyy CloudWatchiin. Kentät ovat samat kuin suorituspalvelun JSON-lokeissa: time, level, logger, message, lokituskonteksti
  (timbre/*context*) juuritason kenttinä sekä virheen stack_trace rivitaulukkona. Virhe saa
  stack_trace-kentän vain, kun poikkeus annetaan lokituskutsun ensimmäisenä argumenttina.
  Cloud-basen ovara-metrics-stackin metriikkasuodattimet käyttävät kenttiä level ja
  logMetricsOperation."
  (:require [cheshire.core :as json]
            [clojure.repl :as repl]
            [clojure.string :as string]
            [taoensso.timbre :as timbre])
  (:import (clojure.lang Named)
           (java.time ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.util Date)))

(def ^:private ^DateTimeFormatter time-formatter
  (-> (DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
      (.withZone ZoneOffset/UTC)))

; Stack tracen enimmäispituus merkkeinä. Fargate pilkkoo yli 16 kilotavun lokirivin useaksi
; CloudWatch-tapahtumaksi, jolloin rivi ei ole enää JSONia eikä metriikkasuodatin tunnista virhettä.
(def ^:private max-stack-trace-length 12000)

(def ^:private truncated-marker "... (stack trace katkaistu)")

(defn- cause-chain
  "Poikkeus ja sen syyt uloimmasta juurisyyhyn. Katkaisee kehän, jos syyketju viittaa itseensä."
  [^Throwable t]
  (loop [chain [] current t]
    (if (or (nil? current) (some #(identical? current %) chain))
      chain
      (recur (conj chain current) (.getCause ^Throwable current)))))

(defn- common-frame-count
  "Montako kutsupinon viimeistä kehystä on samoja kuin ympäröivän poikkeuksen kutsupinossa."
  [trace enclosing-trace]
  (count (take-while true? (map = (rseq trace) (rseq enclosing-trace)))))

; Clojure-funktion kutsumetodit. Funktio on oma luokkansa, joten metodin nimi ei kerro kehyksestä mitään.
(def ^:private fn-invoke-methods #{"invoke" "invokeStatic" "invokePrim" "doInvoke" "applyTo"})

(defn- frame-line
  "Kutsupinon kehys rivinä. Clojure-koodin kehyksestä kirjoitetaan nimiavaruus ja funktio Clojuren
  nimillä (ataru.background-job.job/start eikä ataru.background_job.job$start.invoke), jotta nimet ovat
  samat kuin koodissa ja tekstihaut, kuten metriikkasuodattimen \"background-job\", osuvat niihin.
  Muut kehykset kirjoitetaan sellaisenaan."
  [^StackTraceElement frame]
  (let [file   (.getFileName frame)
        method (.getMethodName frame)]
    (if (and file (re-find #"\.cljc?$" file))
      (str "at " (repl/demunge (.getClassName frame))
           (when-not (fn-invoke-methods method) (str "." method))
           " (" file ":" (.getLineNumber frame) ")")
      (str "at " frame))))

(defn- throwable-lines
  "Yhden poikkeuksen rivit: otsikko, omat kehykset ja maininta ympäröivän poikkeuksen kanssa yhteisistä.
  Peräkkäiset samat rivit (saman funktion invoke ja invokeStatic) kirjoitetaan vain kerran."
  [^Throwable t ^Throwable enclosing root-cause?]
  (let [trace  (vec (.getStackTrace t))
        common (if enclosing
                 (common-frame-count trace (vec (.getStackTrace enclosing)))
                 0)]
    (concat [(str (when-not root-cause? "Wrapped by: ") t)]
            (dedupe (map frame-line (subvec trace 0 (- (count trace) common))))
            (when (pos? common)
              [(str "... " common " common frames omitted")]))))

(defn- truncate-lines
  "Rivit alusta niin pitkälle kuin enimmäispituuteen mahtuu. Jos rivejä jää pois, loppuun lisätään
  katkaisusta kertova rivi."
  [lines]
  (loop [kept [] length 0 remaining lines]
    (if-let [^String line (first remaining)]
      (let [room (- max-stack-trace-length length)]
        (if (> (count line) room)
          (cond-> kept
            (pos? room) (conj (subs line 0 room))
            true        (conj truncated-marker))
          (recur (conj kept line) (+ length (count line) 1) (rest remaining))))
      kept)))

(defn- stack-trace-lines
  "Stack trace riveinä samassa muodossa kuin suorituspalvelun JSON-lokeissa: juurisyy ensin ja sitä
  ympäröivät poikkeukset Wrapped by -riveinä, rivit ilman sisennystä. Juurisyy ensin, jotta se säilyy,
  kun pitkä stack trace katkaistaan enimmäispituuteen."
  [^Throwable t]
  (let [chain (cause-chain t)]
    (->> (map vector chain (cons nil chain))
         reverse
         (map-indexed (fn [index [throwable enclosing]]
                        (throwable-lines throwable enclosing (zero? index))))
         (apply concat)
         truncate-lines)))

(defn- json-safe
  "Kontekstin arvo sellaisenaan, jos se on yksinkertainen JSON-arvo, muuten merkkijonona.
  Näin lokitus ei kaadu arvoon, jota ei voi sarjallistaa."
  [value]
  (if (or (string? value) (number? value) (boolean? value))
    value
    (str value)))

(defn- field-name
  "Kontekstin avain kentän nimeksi. Muu kuin keyword, symboli tai merkkijono muutetaan merkkijonoksi."
  [k]
  (keyword (if (instance? Named k) (name k) (str k))))

(defn json-output-fn
  "Timbren :output-fn, joka muotoilee lokitapahtuman yhdeksi JSON-riviksi."
  [{:keys [level ?ns-str msg_ ?err instant context]}]
  (let [message (force msg_)
        fields  (array-map :time    (.format time-formatter (.toInstant ^Date instant))
                           :level   (string/upper-case (name level))
                           :logger  ?ns-str
                           :message (if (and ?err (string/blank? message))
                                      (str ?err)
                                      message))
        ; Konteksti ei saa korvata peruskenttiä. Tyhjät arvot jätetään pois (esim. slf4j-timbren
        ; jokaiseen SLF4J-lokiriviin lisäämä :marker nil).
        context (when (map? context)
                  (->> context
                       (remove (fn [[_ v]] (nil? v)))
                       (map (fn [[k v]] [(field-name k) (json-safe v)]))
                       (remove (fn [[k _]] (or (contains? fields k) (= :stack_trace k))))))]
    (json/generate-string
      (cond-> (into fields context)
        ?err (assoc :stack_trace (stack-trace-lines ?err))))))

(defn configure-json-logging!
  "Vaihtaa Timbren lokirivien muotoilun JSONiksi. Appenderit säilyvät ennallaan (oletuksena stdout,
  error- ja fatal-tason rivit stderr)."
  []
  (timbre/merge-config! {:output-fn json-output-fn}))

(defn log-operation
  "Lokittaa operaation valmistumismerkinnän CloudWatchin lokimetriikkaa varten. Operaation nimi
  kirjoitetaan viestin lisäksi juuritason kenttään logMetricsOperation, jota metriikkasuodatin käyttää."
  [operation]
  (timbre/with-context+ {:logMetricsOperation operation}
    (timbre/info (str "Operaatio " operation " valmis"))))
