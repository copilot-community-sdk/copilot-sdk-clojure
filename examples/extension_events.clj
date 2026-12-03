(ns extension-events
  "Observe extension configuration changes without a model or account.
  The notification identifies the session; it is not an extension inventory."
  (:require [clojure.core.async :as a]
            [copilot.sdk :as copilot]))

(defn -main []
  (copilot/with-client [client {:mode :empty :base-directory "target/copilot-demo"}]
    (let [changes (copilot/extension-host-state-events client)]
      (try
        (copilot/await!! (copilot/set-extension-host-state-notifications! client true))
        (copilot/with-session [session client {:tools {:available-tools []} :extensions {:enabled? false}}]
          (println "Opened session:" (copilot/session-id session))
          (let [[value port] (a/alts!! [changes (a/timeout 10000)])]
            (when-not (= port changes)
              (throw (ex-info "Timed out waiting for extension state" {})))
            (when-let [error (:error value)] (throw error))
            (when (nil? value) (throw (ex-info "Extension-state subscription closed" {})))
            (println "Extension state changed:" value))
          (copilot/await!! (copilot/set-extension-host-state-notifications! client false)))
        (finally (a/close! changes))))))
