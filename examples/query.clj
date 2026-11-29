(ns query
  "Ask one question. query-once!! opens a client and a session, waits for the
  reply text, then closes both."
  (:require [copilot.sdk.helpers :as h]))

;; :empty mode turns off repository hooks, skills and memory by default. Keep
;; session state in a private directory and sign in with your GitHub CLI
;; account. An empty tool list means that the model can only reply with text.
(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})

(defn -main []
  (let [prompt "What is the capital of Japan? Answer in one sentence."]
    (println "You:" prompt)
    (println "Assistant:" (h/query-once!! config prompt))))
