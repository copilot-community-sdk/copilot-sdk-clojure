(ns structured-output-primitive
  "Extract action items using a turn and JSON decoding instead of query-json!!."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt
  "The beta opens Friday. Kim will send invitations. Lee will update the guide.")

(def note-schema
  {:type "object"
   :properties {:summary {:type "string" :description "A one-sentence summary of the note."}
                :actions {:type "array" :items {:type "string"}
                          :description "Action items stated in the note. Use [] if there are none."}}
   :required ["summary" "actions"]
   :additionalProperties false})

(defn- nonblank-text? [value]
  (and (string? value) (not (str/blank? value))))

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (printf "Extracting action items from this note (preview): %.500s%n" prompt)
   (copilot/with-client [client client-options]
     (copilot/with-session
       [session client (assoc session-options :tools {:available-tools []}
                              :system-message {:mode :append
                                               :content "Summarize the meeting note. Extract only agreed actions. Do not invent tasks."})]
       (let [reply (copilot/send-and-wait!! session {:prompt prompt :response-schema note-schema})
             {:strs [summary actions] :as note} (h/decode-json (get-in reply [:data :content]))]
         (when-not (and (map? note) (= #{"summary" "actions"} (set (keys note)))
                        (nonblank-text? summary) (vector? actions) (every? nonblank-text? actions))
           (throw (ex-info "Expected a summary string and an array of action items" {})))
         (printf "Summary: %.500s%nAction items (%d; up to 5 shown):%n" summary (count actions))
         (doseq [action (take 5 actions)]
           (printf "  - %.240s%n" action))
         note)))))

(defn -main [state-dir & args]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir
                          :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
