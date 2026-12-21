(ns permission-bash
  "Run one exact Bash command and reject a different one. This example runs a
  real process. A pre-tool hook denies any call except the two demo commands
  in the demo directory; the permission handler approves only the greeting."
  (:require [clojure.java.io :as io]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(def work-dir (.getCanonicalPath (io/file "target/copilot-demo/bash")))
(def hello "/usr/bin/printf 'Hello from Bash.\\n'")
(def goodbye "/usr/bin/printf 'Goodbye from Bash.\\n'")

(defn- demo-commands-only [{:keys [working-directory tool-name tool-args]} _]
  (when-not (and (= work-dir working-directory) (= "bash" tool-name) (#{hello goodbye} (:command tool-args)))
    {:permission-decision :deny :permission-decision-reason "Only the demo commands can run."}))

(defn- approve-hello [{:keys [kind full-command-text request-sandbox-bypass managed-approval-required]}
                      {:keys [host-auto-approval-allowed?]}]
  ;; Never approve a request to leave the sandbox, or one that policy reserves for a person.
  (if (and host-auto-approval-allowed? (= kind "shell") (= hello full-command-text)
           (not request-sandbox-bypass) (not managed-approval-required))
    (do (println "Permission: approved" full-command-text)
        {:kind :attributed :result {:kind :approve-once}
         :decision-context {:source :host-policy :surface :sdk :outcome :auto-approved}})
    (do (println "Permission: rejected" full-command-text)
        {:kind :reject :feedback "Only the demo greeting is allowed."})))

(defn -main []
  (.mkdirs (io/file work-dir))
  (copilot/with-client [client client-options]
    (copilot/with-session [session client {:working-directory work-dir
                                           :tools {:available-tools ["builtin:bash"]}
                                           :hooks {:handlers {:on-pre-tool-use demo-commands-only}}
                                           :permissions {:on-request approve-hello}}]
      (doseq [command [hello goodbye]]
        (let [prompt (str "Call bash once with exactly this command and a short description. "
                          "Report the result; do not retry.\n" command)]
          (println "You:" prompt)
          (println "Assistant:" (h/query!! session prompt)))))))
