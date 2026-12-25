(ns odato.ui.chart
  "Charts, as declarative Vega-Lite specs: nothing here draws. The browser does,
  through the `<vega-chart>` element (components/ui/js/vega-chart.js)."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]))

(def ^:private severity-colours
  "The colour of a severity's bar, and that of the count written on it:
  Tailwind's rose, amber and slate, as the severities' chips."
  [["blocker" "#e11d48" "#ffffff"]
   ["major" "#fbbf24" "#0f172a"]
   ["minor" "#cbd5e1" "#0f172a"]])

(def ^:private font "Inter, ui-sans-serif, system-ui, sans-serif")

(defn- counts-text [counts]
  (str/join ", " (for [{:keys [severity count]} counts] (str count " " severity))))

(defn- colour-scale [f]
  {:domain (mapv first severity-colours) :range (mapv f severity-colours)})

(defn findings-spec
  "The Vega-Lite spec of one bar per row, `{:label :href :counts [{:severity
  :count}]}`, split by severity, each part with its count on it. Bars and
  labels lead to the row's `:href`."
  [rows]
  (let [;; Rows are told apart by their link: two could have the same label.
        row {:field "href" :type "nominal" :sort nil :axis nil}
        link {:field "href"}
        parts (for [{:keys [label href counts]} rows
                    :let [tip (str label ": " (counts-text counts))]
                    [part end] (map vector counts (reductions + (map :count counts)))]
                {:href href :tip tip :severity (:severity part) :count (:count part)
                 :start (- end (:count part)) :end end :middle (- end (/ (:count part) 2.0))})
        extent {:type "quantitative" :axis nil :scale {:nice false}}]
    {:$schema "https://vega.github.io/schema/vega-lite/v6.json"
     :width 170
     :height {:step 22}
     :background nil
     :padding 0
     :config {:font font :view {:stroke nil}}
     :layer
     [{:data {:values (for [r rows] (select-keys r [:label :href]))}
       :mark {:type "text" :align "right" :x -8 :fontSize 12 :color "currentColor"}
       :encoding {:y row :text {:field "label"} :href link}}
      {:data {:values parts}
       :mark {:type "bar" :height 16}
       :encoding {:y row
                  :x (assoc extent :field "start")
                  :x2 {:field "end"}
                  :color {:field "severity" :type "nominal"
                          :scale (colour-scale second)
                          :legend {:orient "bottom" :title nil :symbolType "square"
                                   :labelFontSize 11 :labelColor "currentColor"}}
                  :tooltip {:field "tip"}
                  :href link}}
      {:data {:values parts}
       :mark {:type "text" :fontSize 11 :fontWeight 600}
       :encoding {:y row
                  :x (assoc extent :field "middle")
                  :text {:field "count" :type "quantitative"}
                  :color {:field "severity" :type "nominal" :legend nil :scale (colour-scale last)}
                  :tooltip {:field "tip"}
                  :href link}}]
     :resolve {:scale {:color "independent"}}}))

(defn findings-chart
  "The findings of each row (see `findings-spec`), and the same as text for
  where the chart cannot be drawn or seen."
  [rows]
  [:vega-chart {:spec (json/write-str (findings-spec rows) :escape-slash false)
                :class "text-slate-700 dark:text-slate-300"}
   [:ul {:class "text-sm"}
    (for [{:keys [label href counts]} rows]
      [:li [:a {:href href :class "underline"} label] ": " (counts-text counts)])]])
