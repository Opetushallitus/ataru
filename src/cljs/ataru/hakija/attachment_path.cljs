(ns ataru.hakija.attachment-path)

(defn- path-by-key
  [db field-id k v]
  (let [values-path [:application :answers field-id :values]
        index-of    (fn [attachments]
                      (some (fn [[idx attachment]]
                              (when (= v (get attachment k))
                                idx))
                            (map-indexed vector attachments)))
        values      (get-in db values-path)]
    (when (and (some? v) (vector? values))
      (some (fn [[idx value]]
              (cond
                (vector? value)
                (when-let [attachment-idx (index-of value)]
                  (conj values-path idx attachment-idx))

                (= v (get value k))
                (conj values-path idx)))
            (map-indexed vector values)))))

(defn path-by-upload-id
  "Path to the attachment carrying the given upload id, or nil when it is no longer
   part of the answer. An upload in flight must locate its row this way rather than
   by the position it was started at: removing an attachment, or a question group
   row, shifts the indices of everything after it, and uploads outlive the list they
   were started from. Inside a question group the values are a vector of rows, each
   a vector of attachments, so the search descends one level into those. A nil upload
   id finds nothing, rather than the first attachment that has none."
  [db field-id upload-id]
  (path-by-key db field-id :upload-id upload-id))

(defn path-by-local-id
  "Polku liitteeseen, jolla on annettu selainpään tunniste, tai nil, jos liite ei enää
   ole vastauksessa. Tunniste säilyy liitteellä latauksen valmistuttua, toisin kuin
   latauksen tunniste, joten sillä löytyy myös jo ladattu liite."
  [db field-id local-id]
  (path-by-key db field-id :local-id local-id))

(defn path-by-attachment-key
  "Polku tallennettuun liitteeseen sen avaimella, tai nil, jos liite ei enää ole
   vastauksessa."
  [db field-id attachment-key]
  (path-by-key db field-id :value attachment-key))

(defn question-group-idx-of-path
  "The question group row of an attachment path, or nil for an attachment outside
   any question group."
  [path]
  (when (= 6 (count path))
    (nth path 4)))
