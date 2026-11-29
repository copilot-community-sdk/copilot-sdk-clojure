(ns structured-output
  "Extract a summary and action items from a meeting note. query-json!!
  requests output that matches a JSON schema and decodes the reply."
  (:require [copilot.sdk.helpers :as h]))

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
        {:strs [summary actions]} (h/with-conversation [session config]
                                    (h/query-json!! session {:prompt note :response-schema note-schema}))]
    ;; The schema requests this shape; check it before using the data.
    (when-not (and (string? summary) (vector? actions) (every? string? actions))
      (throw (ex-info "The reply does not match the note schema" {:summary summary :actions actions})))
    (println "Summary:" summary)
    (doseq [action actions]
      (println "Action:" action))))
