(ns basic-chat
  "Ask a follow-up question in the same conversation. with-conversation keeps
  one session open, so the second answer can refer to the first."
  (:require [copilot.sdk.helpers :as h]))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})

(defn -main []
  (h/with-conversation [session config]
    (doseq [prompt ["What makes a rainbow? Answer in two sentences."
                    "Name one condition from your answer that I could look for outside."]]
      (println "You:" prompt)
      (println "Assistant:" (h/query!! session prompt)))))
