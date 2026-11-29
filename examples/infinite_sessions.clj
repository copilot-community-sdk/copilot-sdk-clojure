(ns infinite-sessions
  "Configure automatic context compaction. When the context window fills past
  a threshold, the runtime compacts older turns so the session can continue.
  A short conversation does not reach the threshold."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}
             :system-message {:mode :replace :content "Answer concisely in one sentence."}
             :state {:infinite-sessions {:enabled? true
                                         :background-compaction-threshold 0.80
                                         :buffer-exhaustion-threshold 0.95}}}})

(defn -main []
  (h/with-conversation [session config]
    (doseq [prompt ["What is the capital of France?" "What is the capital of Japan?" "What is the capital of Brazil?"]]
      (println "You:" prompt)
      (println "Assistant:" (h/query!! session prompt)))
    (let [history (copilot/await!! (copilot/history session))]
      (println "Compactions:" (count (filter #(= :copilot/session.compaction_complete (:type %)) history))))))
