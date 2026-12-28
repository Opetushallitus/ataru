(ns ataru.application-common.components.button-component
  (:require [schema.core :as s]))

(s/defschema AriaAttributes
  {(s/optional-key :aria-haspopup) (s/eq "listbox")
   (s/optional-key :aria-expanded) s/Bool
   (s/optional-key :aria-controls) s/Str})

(s/defn button
  [{:keys [label
           on-click
           aria-attrs
           data-test-id
           on-blur
           disabled?
           id]} :- {:label                         s/Any
                    :on-click                      s/Any
                    (s/optional-key :aria-attrs)   AriaAttributes
                    (s/optional-key :data-test-id) s/Str
                    (s/optional-key :on-blur)      s/Any
                    (s/optional-key :disabled?)    s/Bool
                    (s/optional-key :id)           s/Str}
   & children]
  [:button.a-button
   (cond-> {:type         "button"
            :on-click     on-click
            :disabled     (boolean disabled?)
            :data-test-id data-test-id}

           (seq aria-attrs)
           (merge aria-attrs)

           (fn? on-blur)
           (assoc :on-blur on-blur)

           (not (nil? id))
           (assoc :id id))
   label
   children])
