{:provided {:omit-source               true
            :aot                       :all
            :clean-non-project-classes true
            :java-source-paths         ["java"]
            :javac-options             ["--release" "11" "-g:none"]
            :jar-exclusions            [#"\.java"]}

 :dev      {:dependencies      [[org.clojure/clojure "1.12.8"]]
            :java-source-paths ["java"]
            :plugins           [[dev.weavejester/lein-cljfmt "0.16.6"]]
            ;; lein fmt       - reformat Clojure sources and tests in place
            ;; lein fmt-check - report formatting problems, change nothing
            :aliases           {"fmt"       ["cljfmt" "fix"]
                                "fmt-check" ["cljfmt" "check"]}}}
