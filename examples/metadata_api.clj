(ns metadata-api
  "Read the runtime status and the metadata of a saved session, then delete
  the session. No model turn is needed, so no account is needed."
  (:require [copilot.sdk :as copilot]))

(defn -main []
  (copilot/with-client [client {:mode :empty :base-directory "target/copilot-demo"}]
    (let [{:keys [version protocol-version]} (copilot/await!! (copilot/status client))
          ;; A named session is listed in the store before its first turn.
          id (copilot/with-session [session client {:tools {:available-tools []} :name "Metadata example"}]
               (copilot/session-id session))
          {:keys [modified-time]} (copilot/await!! (copilot/session-metadata client id))]
      (println "Runtime:" version "| protocol:" protocol-version)
      (println "Saved sessions:" (count (copilot/await!! (copilot/list-sessions client))))
      (println "Session" id "| last modified:" (str modified-time))
      (copilot/delete-session!! client id)
      (println "Deleted session" id))))
