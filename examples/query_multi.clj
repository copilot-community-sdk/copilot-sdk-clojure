(ns query-multi
  "Reuse one client for independent questions. Each question has its own
  session, so no answer sees the history of another."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn -main []
  (copilot/with-client [client client-options]
    (doseq [prompt ["What is 2+2?" "What is the capital of Japan?" "Who wrote Hamlet?"]]
      (copilot/with-session [session client {:tools {:available-tools []}}]
        (println "You:" prompt)
        (println "Assistant:" (h/query!! session prompt))))))
