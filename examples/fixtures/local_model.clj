(ns fixtures.local-model
  "Point every client and session in this JVM at a test model. The offline
  runners call install! before an example's -main; examples never use it."
  (:require [copilot.sdk :as copilot]))

(defn install!
  "Pass the options that examples give to open-client!!, open-session!! and
  resume-session!! through the :client, :session and :resume functions.
  :resume defaults to :session. The SDK, native runtime and protocol stay real."
  [{:keys [client session resume] :or {client identity session identity}}]
  (let [resume (or resume session)]
    (alter-var-root #'copilot/open-client!!
                    (fn [open] (fn [options] (open (client options)))))
    (alter-var-root #'copilot/open-session!!
                    (fn [open] (fn [c options] (open c (session options)))))
    (alter-var-root #'copilot/resume-session!!
                    (fn [open] (fn [c id options] (open c id (resume options)))))))
