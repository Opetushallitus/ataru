(ns ataru.maksut.maksut-util)

(defn lasku-totals
  "Muuntaa laskun verottoman summan ja alv-prosentin merkkijonoista numeroiksi ja lisää summaan alv:n."
  [{:keys [amount vat]}]
  (let [amount (bigdec amount)
        vat    (some-> vat bigdec)]
    {:amount (if vat
               (+ amount (* amount (/ vat 100)))
               amount)
     :vat    vat}))
