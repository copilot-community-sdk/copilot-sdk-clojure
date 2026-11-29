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

(def ^:private runners #{"live_examples.clj" "offline_examples.clj"})

(defn- example-files []
  (filter #(and (.isFile ^java.io.File %) (str/ends-with? (.getName ^java.io.File %) ".clj")
                (not (runners (.getName ^java.io.File %))))
          (.listFiles (io/file "examples"))))

(defn- file-ns [^java.io.File file]
  (symbol (-> (.getName file) (str/replace #"\.clj$" "") (str/replace "_" "-"))))

(deftest examples-are-standalone-scripts
  (let [examples (set (map file-ns (example-files)))]
    (doseq [file (example-files)]
      (testing (.getName ^java.io.File file)
        (let [[ns-form & forms] (read-forms file)
              mains (filter #(and (seq? %) (= 'defn (first %)) (= '-main (second %))) forms)
              requires (for [clause (drop 2 ns-form)
                             :when (and (seq? clause) (= :require (first clause)))
                             lib (rest clause)]
                         (if (vector? lib) (first lib) lib))]
          (is (= (file-ns file) (second ns-form)))
          (is (not-any? examples requires) "An example must not require another example")
          ;; Only a UI host can dispatch commands, so that example only defines them.
          (when-not (= 'commands (second ns-form))
            (is (= [[]] (map #(nth % 2) mains)) "Run with a no-argument -main")))))
    (let [portable (some #(when (and (seq? %) (= 'portable (second %))) (second (nth % 2)))
                         (read-forms "examples/live_examples.clj"))]
      (is (seq portable))
      (is (every? examples portable) "Every live example has its own file"))))
