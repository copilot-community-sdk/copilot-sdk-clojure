(ns elicitation-provider
  "Answer a form request in application code. The application fills only its
  own form and declines everything else, including forms from other sources
  and requests to open a URL. No model turn is needed, so no account is needed."
  (:require [clojure.core.async :as a]
            [copilot.sdk :as copilot]))

(def form
  {:message "Choose a color for the sample card."
   :requested-schema {:type "object" :properties {:color {:type "string" :enum ["Blue" "Green"]}}}})

(defn handle-request [{:keys [message requested-schema elicitation-source url]}]
  (if (and (nil? url) (nil? elicitation-source)
           (= form {:message message :requested-schema requested-schema}))
    {:action :accept :content {"color" "Blue"}}
    (do (println "Declined:" message)
        {:action :decline})))

(defn -main []
  (copilot/with-client [client {:mode :empty :base-directory "target/copilot-demo"}]
    (copilot/with-session [session client {:tools {:available-tools []}
                                           :interaction {:on-elicitation-request handle-request}}]
      ;; elicit! waits for an answer without a timer, so bound the wait here.
      ;; Leaving the session scope abandons an unanswered form.
      (let [reply (copilot/elicit! session form)
            [result port] (a/alts!! [reply (a/timeout 10000)])]
        (when-not (= port reply)
          (throw (ex-info "The form was not answered in time" {})))
        (when-let [error (:error result)] (throw error))
        (let [{:keys [action content]} (:ok result)]
          (println "Form:" (name action) "| color:" (get content "color")))))))
