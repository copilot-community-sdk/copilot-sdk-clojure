(ns structured-output-primitive
  "Request structured output without query-json!!. send-and-wait!! returns
  the final assistant event, and decode-json reads its text."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}
             :system-message {:mode :append
                              :content "Summarize the meeting note. Extract only agreed actions. Do not invent tasks."}}})

(def note-schema
  {:type "object"
   :properties {:summary {:type "string" :description "A one-sentence summary of the note."}
                :actions {:type "array" :items {:type "string"}
                          :description "Action items stated in the note. Use [] if there are none."}}
   :required ["summary" "actions"]
   :additionalProperties false})

(defn -main []
  (let [note "The beta opens Friday. Kim will send invitations. Lee will update the guide."
        event (h/with-conversation [session config]
                (copilot/send-and-wait!! session {:prompt note :response-schema note-schema}))
        {:strs [summary actions]} (h/decode-json (get-in event [:data :content]))]
    ;; The schema requests this shape; check it before using the data.
    (when-not (and (string? summary) (vector? actions) (every? string? actions))
      (throw (ex-info "The reply does not match the note schema" {:summary summary :actions actions})))
    (println "Summary:" summary)
    (doseq [action actions]
      (println "Action:" action))))
