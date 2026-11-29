(ns tool-integration
  "Give the model a custom tool. The handler returns :success or :failure with
  text for the model."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def catalog
  {"clojure" "Clojure is a Lisp that runs on the JVM."
   "python" "Python is a general-purpose language."
   "rust" "Rust checks ownership at compile time."})

(def lookup-language
  {:name "lookup_language" :description "Look up a programming language in the demo catalog."
   :parameters {:type "object" :properties {:language {:type "string"}} :required ["language"]}
   :handler (fn [{:keys [language]} _]
              (println "Tool lookup_language:" language)
              (if-let [description (get catalog (str/lower-case language))]
                {:result-type :success :text-result-for-llm description}
                {:result-type :failure :text-result-for-llm "No entry in the example catalog."}))})

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools ["custom:lookup_language"] :definitions [lookup-language]}
             ;; The tool list allows only lookup_language, so approve its calls.
             :permissions {:on-request copilot/approve-all}}})

(defn -main []
  (h/with-conversation [session config]
    (doseq [language ["Clojure" "Rust" "COBOL"]]
      (let [prompt (str "Call lookup_language for " language ". Report its description, or say it was not found.")]
        (println "You:" prompt)
        (println "Assistant:" (h/query!! session prompt))))))
