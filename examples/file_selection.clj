(ns file-selection
  "Attach selected text from a file to a question. The model receives the
  selected text, not the whole file, and no tool is needed to read it."
  (:require [clojure.java.io :as io]
            [copilot.sdk.helpers :as h]))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []}}})

(defn -main []
  (let [file (io/file "target/copilot-demo/garden-note.txt")
        selected "The community garden grows lemon thyme."]
    (io/make-parents file)
    (spit file (str selected "\nThe next workday is Saturday.\n"))
    (println "Assistant:"
             (h/query-once!! config
                             {:prompt "Which herb grows in the attached garden note?"
                              :attachments [{:type :selection
                                             :file-path (.getAbsolutePath file)
                                             :display-name (.getName file)
                                             :text selected
                                             :selection-range {:start {:line 0 :character 0}
                                                               :end {:line 0 :character (count selected)}}}]}))))
