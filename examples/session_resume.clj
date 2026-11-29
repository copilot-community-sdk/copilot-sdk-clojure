(ns session-resume
  "Close a session, resume it by ID, and continue the conversation. Closing a
  session detaches it; its history stays in the client's store."
  (:require [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(def session-options {:tools {:available-tools []}})

(defn- ask [session prompt]
  (println "You:" prompt)
  (println "Assistant:" (h/query!! session prompt)))

(defn -main []
  (copilot/with-client [client client-options]
    (let [id (copilot/with-session [session client session-options]
               (ask session "Remember the code word PINEAPPLE. Repeat it back.")
               (copilot/session-id session))]
      (copilot/with-resumed-session [session client id session-options]
        (println "Resumed session:" id)
        (ask session "What was the code word? Reply with just the word."))
      ;; Remove the saved conversation from the store.
      (copilot/delete-session!! client id))))
