(ns github.copilot-sdk.example-layout-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- read-forms [file]
  (with-open [reader (java.io.PushbackReader. (io/reader file))]
    (binding [*read-eval* false]
      (loop [forms []]
        (let [form (read {:eof ::end} reader)]
          (if (= ::end form) forms (recur (conj forms form))))))))

(defn- demo-entries []
  (let [definitions (into {} (keep (fn [form]
                                     (when (and (seq? form) (= 'def (first form)))
                                       [(second form) (nth form 2)])))
                          (read-forms "examples/live_examples.clj"))]
    (concat (get definitions 'portable)
            (get definitions 'optional-demos)
            (get definitions 'named-demos))))

(defn- example-source [lib]
  (io/file "examples" (str (-> (str lib) (str/replace "." "/") (str/replace "-" "_")) ".clj")))

(deftest named-demos-are-independent-files
  (let [entries (demo-entries)
        names (conj (mapv first entries) "session-filesystem")]
    (is (= (count names) (count (set names))) "Demo names must be unique")
    (doseq [[name entry] entries]
      (let [run (if (vector? entry) (first entry) (first (second entry)))]
        (is (= (symbol name "run") run) (str name " launches its own example"))))
    (doseq [name names]
      (testing name
        (let [file (io/file "examples" (str (str/replace name "-" "_") ".clj"))]
          (is (.isFile file) "The demo has its own file")
          (when (.isFile file)
            (let [forms (read-forms file)
                  ns-form (first forms)
                  functions (into #{} (keep (fn [form]
                                              (when (and (seq? form) (= 'defn (first form)))
                                                (second form))))
                                  forms)
                  requires (for [clause (drop 2 ns-form)
                                 :when (and (seq? clause) (= :require (first clause)))
                                 lib (rest clause)]
                             (if (vector? lib) (first lib) lib))]
              (is (= (symbol name) (second ns-form)))
              (is (contains? functions 'run))
              (is (contains? functions '-main))
              (is (not-any? #(.isFile (example-source %)) requires)
                  "The demo must not require another example"))))))))
