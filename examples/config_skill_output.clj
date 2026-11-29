(ns config-skill-output
  "Configure skills and large tool output. The demo skill is installed but
  disabled. A tool result above the size limit is saved to a file; the model
  receives a preview and the file path."
  (:require [clojure.java.io :as io]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(def skills-dir (io/file "target/copilot-demo/skills"))
(def output-dir (io/file "target/copilot-demo/tool-output"))

(def big-output
  {:name "big_output" :description "Return a large text sample."
   :parameters {:type "object" :properties {}}
   :handler (fn [_ _] (.repeat "0123456789\n" 10000))})

(defn- print-skill [{:keys [type data]}]
  (when (= type :copilot/session.skills_loaded)
    (doseq [{:keys [name enabled]} (:skills data) :when (= name "garden-label")]
      (println "Skill:" name "| enabled:" enabled))))

(defn -main []
  (let [skill (io/file skills-dir "garden-label" "SKILL.md")]
    (io/make-parents skill)
    (spit skill (str "---\nname: garden-label\ndescription: Write a label for a kitchen herb.\n---\n"
                     "Give the plant name and one care tip in a single line.\n")))
  (copilot/with-client [client client-options]
    (copilot/with-session
      [session client {:skills {:enabled? true
                                :directories [(.getAbsolutePath skills-dir)]
                                :disabled-skills ["garden-label"]}
                       :tools {:available-tools ["custom:big_output"] :definitions [big-output]
                               :large-output {:enabled? true :max-size-bytes 2000
                                              :output-directory (.getAbsolutePath output-dir)}}
                       ;; The tool list allows only big_output, so approve its calls.
                       :permissions {:on-request copilot/approve-all}
                       :events {:on-event print-skill}}]
      (println "Assistant:" (h/query!! session "Call big_output once with no arguments, then reply with just DONE."))
      (doseq [file (.listFiles output-dir)]
        (println "Saved tool output:" (.getName file) "|" (.length file) "bytes")))))
