(ns honeyeql.core
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [edn-query-language.core :as eql]
            [honey.sql.helpers :as hsql-helpers]
            [honeyeql.db-adapter.core :as db]
            [honeyeql.debug :refer [trace>>]]
            [honeyeql.dsl :as dsl]
            [honeyeql.meta-data :as heql-md]
            [inflections.core :as inf]))

(def ^:no-doc default-heql-config {:attr/return-as :naming-convention/qualified-kebab-case
                                   :eql/mode       :eql.mode/lenient})

(defn- eql-ident? [x]
  (and (vector? x) ((comp not map? second) x)))

(defn- transform-honeyeql-query [eql-query]
  (cond
    (keyword? eql-query) eql-query
    (vector? eql-query) eql-query
    (map? eql-query) (let [first-key (ffirst eql-query)
                           props     (->> (eql-query first-key)
                                          (map transform-honeyeql-query)
                                          vec)]
                       (cond
                         (keyword? first-key) {first-key props}
                         (list? first-key) {first-key props}
                         (eql-ident? first-key) {first-key props}
                         :else {(apply list first-key) props}))))

(defn- transform-honeyeql-queries [eql-queries]
  (let [eql-queries (if (vector? eql-queries) eql-queries (vector eql-queries))]
    (vec (map transform-honeyeql-query eql-queries))))



(defn- function-args-attribute-ident [{:keys [key]}]
  (cond
    (dsl/function-expression? key) (rest key)
    (and (dsl/alias-expression? key)
         (dsl/function-expression? (first key))) (rest (first key))
    :else nil))

(defn- eql-node->attr-ident [{:keys [key type dispatch-key]}]
  (cond
    (and (= :prop type) (keyword? key)) key
    (and (= :prop type) (dsl/function-expression? key)) (second key)
    (and (= :prop type) (dsl/alias-expression? key)) (if (dsl/function-expression? (first key))
                                                       (second (first key))
                                                       (first key))
    (and (= :prop type) (dsl/attribute-path-expression? key)) (first key)
    (and (= :join type) (dsl/attribute-path-expression? key)) (ffirst key)
    (and (= :join type) dispatch-key) key))

(defn- composite-ref-keys? [{:attr.column.ref/keys [left right]}]
  (and (coll? left) (coll? right) (= (count left) (count right))))

(defn- composite-pred-join [heql-meta-data {:attr.column.ref/keys [left right]} alias pred-fn]
  (->> (map (fn [[left right]]
              (pred-fn heql-meta-data
                       #:attr.column.ref{:left left :right right}
                       alias))
            (partition 2 (interleave left right)))
       (concat [:and])
       vec))

(defn- one-to-*-join-predicate [heql-meta-data {:attr.column.ref/keys [left right] :as ref-keys} alias]
  (if (composite-ref-keys? ref-keys)
    (composite-pred-join heql-meta-data ref-keys alias one-to-*-join-predicate)
    [:=
     (keyword (str (:parent alias) "." (heql-md/attr-column-name heql-meta-data left)))
     (keyword (str (:self alias) "." (heql-md/attr-column-name heql-meta-data right)))]))

(defn- many-to-many-join-predicate [heql-meta-data {:attr.column.ref/keys [left right]
                                                    :as                   join-attr-md} alias assoc-table-alias]
  (let [{:attr.column.ref.associative/keys [left-ident right-ident]} join-attr-md]
    [:and
     [:=
      (keyword (str (:parent alias) "." (heql-md/attr-column-name heql-meta-data left)))
      (keyword (str assoc-table-alias "." (heql-md/attr-column-name heql-meta-data left-ident)))]
     [:=
      (keyword (str assoc-table-alias "." (heql-md/attr-column-name heql-meta-data right-ident)))
      (keyword (str (:self alias) "." (heql-md/attr-column-name heql-meta-data right)))]]))

(defmethod ^{:private true} dsl/eql->hsql :root [db-adapter heql-meta-data eql-node]
  (dsl/eql->hsql db-adapter heql-meta-data (first (:children eql-node))))

(defn- eql-ident->hsql-predicate [db-adapter [attr-ident value] alias]
  (let [heql-meta-data (:heql-meta-data db-adapter)
        attr-col-name  (heql-md/attr-column-name heql-meta-data attr-ident)
        attr-value     (heql-md/coerce-attr-value db-adapter :to-db attr-ident value)]
    [:= (keyword (str (:self alias) "." attr-col-name)) attr-value]))

(defn- eql-ident-key->hsql-predicate [db-adapter eql-ident-key alias]
  (let [predicates (map #(eql-ident->hsql-predicate db-adapter % alias) (partition 2 eql-ident-key))]
    (if (< 1 (count predicates))
      (conj predicates :and)
      (first predicates))))

(defn- resolve-group-by-column [db-adapter eql-node attr-ident]
  (->> (:children eql-node)
       (filter #(= attr-ident (:key %)))
       first
       :alias
       (db/resolve-one-to-one-relationship-alias db-adapter)))

(defn- hsql-column
  ([db-adapter attr-ident-or-rel-attr-ident eql-node]
   (hsql-column db-adapter attr-ident-or-rel-attr-ident eql-node false))
  ([db-adapter attr-ident-or-rel-attr-ident eql-node group-by-column]
   (let [heql-meta-data    (:heql-meta-data db-adapter)
         attr-ident        (if (keyword? attr-ident-or-rel-attr-ident) attr-ident-or-rel-attr-ident (last attr-ident-or-rel-attr-ident))
         attr-md           (heql-md/attr-meta-data heql-meta-data attr-ident)
         attr-col-name     (:attr.column/name attr-md)
         attr-col-ref-type (:attr.column.ref/type attr-md)
         eql-node          (if (keyword? attr-ident-or-rel-attr-ident)
                             eql-node
                             (first (filter #(= (:key %) (first attr-ident-or-rel-attr-ident)) (:children eql-node))))
         {:keys [self parent]} (:alias eql-node)]
     (if (and group-by-column (= :attr.column.ref.type/one-to-one attr-col-ref-type))
       (resolve-group-by-column db-adapter eql-node attr-ident)
       (if (keyword? attr-ident-or-rel-attr-ident)
         (keyword (str self "." attr-col-name))
         (keyword (str parent "__" self)
                  (str (namespace (:attr/ident attr-md)) "/" (name (:attr/ident attr-md)))))))))

(defn- order-by-clause [db-adapter eql-node clause]
  (if (keyword? clause)
    (hsql-column db-adapter clause eql-node)
    (let [[c t]         clause]
      (if (#{:asc :desc} t)
        [(hsql-column db-adapter c eql-node) t]
        (hsql-column db-adapter clause eql-node)))))

(defn- apply-order-by [hsql heql-meta-data clause eql-node]
  (assoc hsql :order-by (map #(order-by-clause heql-meta-data eql-node %) clause)))

(defn- coerce-value [db-adapter eql-node col value]
  (if (coll? value)
    (map #(coerce-value db-adapter eql-node col %) value)
    (if (and (keyword? value) (some? (namespace value)) (heql-md/attribute? (:heql-meta-data db-adapter) value))
      (hsql-column db-adapter value eql-node)
      (heql-md/coerce-attr-value db-adapter :to-db col value))))

(defn- hsql-predicate [db-adapter eql-node clause]
  (let [[op col v1 v2] clause
        hsql-col       (hsql-column db-adapter col eql-node)]
    (if v2
      [op hsql-col (coerce-value db-adapter eql-node col v1) (coerce-value db-adapter eql-node col v2)]
      [op hsql-col (coerce-value db-adapter eql-node col v1)])))

(defn- hsql-join-predicate [db-adapter eql-node join-attr-md self-alias]
  (let [heql-meta-data      (:heql-meta-data db-adapter)
        ref-type            (:attr.column.ref/type join-attr-md)
        alias               {:self   self-alias
                             :parent (get-in eql-node [:alias :self])}
        from-relation-ident (heql-md/entity-relation-ident heql-meta-data (:attr.column.ref/right join-attr-md))
        from-clause         [from-relation-ident (keyword self-alias)]]
    (case ref-type
      :attr.column.ref.type/one-to-one [[from-clause]
                                        (one-to-*-join-predicate heql-meta-data join-attr-md alias)]
      :attr.column.ref.type/one-to-many [[from-clause]
                                         (one-to-*-join-predicate heql-meta-data join-attr-md alias)]
      :attr.column.ref.type/many-to-many (let [assoc-table-alias       (str (gensym))
                                               assoc-table-from-clause [(->> (:attr.column.ref.associative/ident join-attr-md)
                                                                             (heql-md/entity-meta-data heql-meta-data)
                                                                             :entity.relation/ident)
                                                                        (keyword assoc-table-alias)]]
                                           [[from-clause assoc-table-from-clause]
                                            (many-to-many-join-predicate heql-meta-data join-attr-md alias assoc-table-alias)]))))

(defn- nested-entity-attr-predicate [db-adapter eql-node clause hsql join-attr-md attr-ident]
  (let [[op _ v1 v2] clause
        attr-ident   (if (qualified-keyword? attr-ident)
                       attr-ident
                       (keyword (name (:attr.ref/type join-attr-md)) (name attr-ident)))]
    (hsql-helpers/where
     hsql
     (hsql-predicate db-adapter eql-node [op attr-ident v1 v2]))))


(defn- nested-entity-predicate
  ([db-adapter eql-node clause]
   (let [[op col] clause
         path (if (and (= :exists op) (keyword? col)) [col] col)]
     (nested-entity-predicate db-adapter eql-node clause path)))

  ([db-adapter eql-node clause [join-attr-ident & remaining-path]]
   (let [heql-meta-data (:heql-meta-data db-adapter)
         self-alias (str (gensym))
         self-eql-node {:alias {:self self-alias}}
         join-attr-md (heql-md/attr-meta-data heql-meta-data join-attr-ident)
         [from join-pred] (hsql-join-predicate db-adapter eql-node join-attr-md self-alias)
         hsql {:select [1] :from from :where join-pred}

         hsql
         (if-let [attr-ident (first remaining-path)]
           (if (or (= :exists (first clause)) (next remaining-path))
             (hsql-helpers/where
              hsql
              (nested-entity-predicate db-adapter self-eql-node clause remaining-path))
             (nested-entity-attr-predicate db-adapter self-eql-node clause hsql join-attr-md attr-ident))
           hsql)]
     [:exists hsql])))

(defn- where-predicate [db-adapter clause eql-node]
  (let [[op col] clause]
    (case op
      :and (concat [:and] (map #(where-predicate db-adapter % eql-node) (rest clause)))
      :or (concat [:or] (map #(where-predicate db-adapter % eql-node) (rest clause)))
      :not (conj [:not] [(where-predicate db-adapter (second clause) eql-node)])
      :exists (nested-entity-predicate db-adapter eql-node clause)
      (if (keyword? col)
        (hsql-predicate db-adapter eql-node clause)
        (nested-entity-predicate db-adapter eql-node clause)))))

(defn- apply-where [hsql db-adapter clause eql-node]
  (hsql-helpers/where hsql (where-predicate db-adapter clause eql-node)))

(defn- apply-group-by [hsql db-adapter clause eql-node]
  (apply hsql-helpers/group-by hsql (map #(hsql-column db-adapter % eql-node true) clause)))

(defn- apply-params [db-adapter hsql eql-node]
  (let [{:keys [limit offset order-by where group-by]} (:params eql-node)]
    (cond-> hsql
      limit  (assoc :limit limit)
      offset (assoc :offset offset)
      order-by (apply-order-by db-adapter order-by eql-node)
      where (apply-where db-adapter where eql-node)
      group-by (apply-group-by db-adapter group-by eql-node)
      :else identity)))

(defn- apply-attribute-path-joins [db-adapter hsql eql-nodes]
  (let [heql-meta-data (:heql-meta-data db-adapter)]
    (reduce
     (fn [hsql {:keys [attr-ident alias]}]
       (let [attr-md (heql-md/attr-meta-data heql-meta-data attr-ident)
             table [(heql-md/ref-entity-relation-ident heql-meta-data attr-ident)
                    (keyword (:self alias))]
             predicate (one-to-*-join-predicate heql-meta-data attr-md alias)]
         (hsql-helpers/left-join hsql table predicate)))
     hsql
     (mapcat :attribute-path/joins eql-nodes))))

(defn- resolve-child-selections [db-adapter heql-meta-data hsql children]
  (db/resolve-children-one-to-one-relationships
   db-adapter
   heql-meta-data
   (apply-attribute-path-joins db-adapter hsql children)
   children))

(defmethod ^{:private true} dsl/eql->hsql :ident-join [db-adapter heql-meta-data eql-node]
  (let [{:keys [key children alias]} eql-node
        hsql                         {:from   [[(heql-md/entity-relation-ident heql-meta-data (first key))
                                                (keyword (:self alias))]]
                                      :where  (eql-ident-key->hsql-predicate db-adapter key alias)
                                      :select (db/select-clause db-adapter heql-meta-data children)}
        hsql                         (apply-params db-adapter hsql eql-node)]
    (resolve-child-selections db-adapter heql-meta-data hsql children)))

(defmethod ^{:private true} dsl/eql->hsql :non-ident-join [db-adapter heql-meta-data eql-node]
  (let [{:keys [children alias]} eql-node
        first-child-ident        (eql-node->attr-ident (first children))
        hsql                     {:from   [[(heql-md/entity-relation-ident heql-meta-data first-child-ident)
                                            (keyword (:self alias))]]
                                  :select (db/select-clause db-adapter heql-meta-data children)}
        hsql                     (apply-params db-adapter hsql eql-node)]
    (resolve-child-selections db-adapter heql-meta-data hsql children)))

(defn- one-to-one-path-hsql
  [heql-meta-data path {:keys [parent self]}]
  (loop [hsql {:from []}
         parent-alias parent
         [attr-ident & remaining-path] path]
    (let [self-alias (if (seq remaining-path) (gensym) self)
          attr-md (heql-md/attr-meta-data heql-meta-data attr-ident)
          table [(heql-md/ref-entity-relation-ident heql-meta-data attr-ident)
                 (keyword self-alias)]
          predicate (one-to-*-join-predicate
                     heql-meta-data attr-md
                     {:parent parent-alias :self self-alias})
          hsql (-> hsql
                   (update :from conj table)
                   (hsql-helpers/where predicate))]
      (if (seq remaining-path)
        (recur hsql self-alias remaining-path)
        hsql))))

(defmethod ^{:private true} dsl/eql->hsql :one-to-one-join
  [db-adapter heql-meta-data eql-node]
  (let [{:keys [key children alias relationship-path]} eql-node
        key (if (dsl/alias-expression? key) (first key) key)
        path (or relationship-path [key])
        hsql (assoc (one-to-one-path-hsql heql-meta-data path alias)
                    :select (db/select-clause db-adapter heql-meta-data children))
        hsql (apply-attribute-path-joins
              db-adapter
              (apply-params db-adapter hsql eql-node)
              children)]
    (db/resolve-one-to-one-relationship db-adapter heql-meta-data hsql eql-node)))

(defmethod ^{:private true} dsl/eql->hsql :one-to-many-join [db-adapter heql-meta-data eql-node]
  (let [{:keys [key children alias]} eql-node
        key                          (if (dsl/alias-expression? key)
                                       (first key)
                                       key)
        join-attr-md                 (heql-md/attr-meta-data heql-meta-data key)
        hsql                         {:from   [[(heql-md/ref-entity-relation-ident heql-meta-data key)
                                                (keyword (:self alias))]]
                                      :where  (one-to-*-join-predicate heql-meta-data join-attr-md alias)
                                      :select (db/select-clause db-adapter heql-meta-data children)}
        hsql                         (apply-attribute-path-joins
                                      db-adapter
                                      (apply-params db-adapter hsql eql-node)
                                      children)]
    (db/resolve-one-to-many-relationship db-adapter heql-meta-data hsql eql-node)))

(defmethod ^{:private true} dsl/eql->hsql :many-to-many-join [db-adapter heql-meta-data eql-node]
  (let [{:keys [key children alias]} eql-node
        key                          (if (dsl/alias-expression? key)
                                       (first key)
                                       key)
        join-attr-md                 (heql-md/attr-meta-data heql-meta-data key)
        assoc-table-alias            (gensym)
        hsql                         {:from   [[(heql-md/ref-entity-relation-ident heql-meta-data key)
                                                (keyword (:self alias))]
                                               [(->> (:attr.column.ref.associative/ident join-attr-md)
                                                     (heql-md/entity-meta-data heql-meta-data)
                                                     :entity.relation/ident)
                                                (keyword assoc-table-alias)]]
                                      :where  (many-to-many-join-predicate heql-meta-data join-attr-md alias assoc-table-alias)
                                      :select (db/select-clause db-adapter heql-meta-data children)}
        hsql                         (apply-attribute-path-joins
                                      db-adapter
                                      (apply-params db-adapter hsql eql-node)
                                      children)]
    (db/resolve-many-to-many-relationship db-adapter heql-meta-data hsql eql-node)))

(defn- json-key-fn [attribute-return-as aggregate-attr-convention key]
  (let [default-key (keyword key)]
    (if (= :naming-convention/qualified-kebab-case attribute-return-as)
      (if (= :aggregate-attr-naming-convention/vector aggregate-attr-convention)
        (if-let [[_ aggr-fun attr-name] (first (re-seq #"(.*)-of-(.*)" (name default-key)))]
          (if-let [[_ inner-aggr-fun outer-aggr-fun] (first (re-seq #"(.*)-(.*)" aggr-fun))]
            [(keyword outer-aggr-fun) [(keyword inner-aggr-fun) (keyword (namespace default-key) attr-name)]]
            [(keyword aggr-fun) (keyword (namespace default-key) attr-name)])
          default-key)
        default-key)
      [default-key (dsl/column-alias attribute-return-as default-key)])))



(defn- json-value-fn [db-adapter attribute-return-as result-attr->coerce-as-attr-ident json-key json-value]
  (let [return-attr-ident (if (= :naming-convention/qualified-kebab-case attribute-return-as)
                            json-key
                            (first json-key))
        coerce-as-attr-ident (get
                              result-attr->coerce-as-attr-ident
                              return-attr-ident
                              return-attr-ident)]
    (heql-md/coerce-attr-value db-adapter :from-db coerce-as-attr-ident json-value)))

(defn- transform-keys [attribute-return-as return-value]
  (if (= :naming-convention/qualified-kebab-case attribute-return-as)
    return-value
    (inf/transform-keys return-value (comp keyword second))))

(defn- handle-non-default-schema [entity-name]
  (if (str/includes? (name entity-name) ".")
    (let [[schema-name table-name] (str/split (name entity-name) #"\.")]
      (keyword schema-name table-name))
    entity-name))

(defn- resolve-eql-nodes [{:keys [entities]} wild-card-select-node]
  (->> (:key wild-card-select-node)
       namespace
       keyword
       handle-non-default-schema
       entities
       :entity/attrs
       (map #(merge wild-card-select-node
                    {:key          %
                     :dispatch-key %
                     :coerce-as-attr-ident %
                     :attr-ident   %}))))

(defn- result-attr->coerce-as-attr-ident [eql-node]
  (->>
   (tree-seq #(seq (:children %)) :children eql-node)
   (keep
    (fn [{:keys [coerce-as-attr-ident] :as node}]
      (when coerce-as-attr-ident
        [(keyword (dsl/select-clause-alias node))
         coerce-as-attr-ident])))
   (into {})))


(declare ^:private enrich-eql-node)

(defn- enrich-attribute-path
  ([db-adapter parent-alias path]
   (first (enrich-attribute-path db-adapter parent-alias path {})))
  ([db-adapter parent-alias path path-aliases]
   (let [heql-meta-data (:heql-meta-data db-adapter)
         terminal-attr-ident (last path)
         terminal-attr-md (heql-md/attr-meta-data heql-meta-data terminal-attr-ident)]

     (when (= :attr.type/ref (:attr/type terminal-attr-md))
       (throw
        (ex-info
         (str "Attribute path must end in a scalar attribute: " terminal-attr-ident)
         {:attribute-path path :attribute terminal-attr-ident})))

     (loop [rel-attr-idents (butlast path)
            expected-entity-ident nil
            parent-alias parent-alias
            path-aliases path-aliases
            joins []
            path-prefix []]
       (if-let [rel-attr-ident (first rel-attr-idents)]
         (let [rel-attr-md (heql-md/attr-meta-data  heql-meta-data rel-attr-ident)
               source-entity-ident (:attr.entity/ident rel-attr-md)
               target-entity-ident (:attr.ref/type rel-attr-md)
               path-prefix (conj path-prefix rel-attr-ident)
               existing-alias (get path-aliases path-prefix)
               self-alias (or existing-alias (gensym))
               new-join? (nil? existing-alias)
               path-aliases (if new-join?
                              (assoc path-aliases path-prefix self-alias)
                              path-aliases)
               joins  (if new-join?
                        (conj joins {:attr-ident rel-attr-ident :alias {:parent parent-alias :self self-alias}})
                        joins)]
           (when-not (= :attr.type/ref (:attr/type rel-attr-md))
             (throw
              (ex-info
               (str "Attribute path can only traverse relationships: " rel-attr-ident)
               {:attribute-path path :attribute rel-attr-ident})))

           (when-not (= :attr.ref.cardinality/one (:attr.ref/cardinality rel-attr-md))
             (throw
              (ex-info
               (str "Cannot project through " rel-attr-ident " because the relationship has cardinality many")
               {:attribute-path path :attribute rel-attr-ident})))

           (when
            (and expected-entity-ident (not= expected-entity-ident source-entity-ident))
             (throw
              (ex-info
               (str "Invalid attribute path at " rel-attr-ident)
               {:attribute-path path
                :attribute rel-attr-ident
                :expected-entity expected-entity-ident
                :actual-entity source-entity-ident})))

           (recur (next rel-attr-idents)
                  target-entity-ident
                  self-alias
                  path-aliases
                  joins
                  path-prefix))

         (do
           (when (and expected-entity-ident (not= expected-entity-ident (:attr.entity/ident terminal-attr-md)))
             (throw
              (ex-info
               (str "Invalid terminal attribute " terminal-attr-ident " in attribute path")
               {:attribute-path path
                :attribute terminal-attr-ident
                :expected-entity expected-entity-ident
                :actual-entity
                (:attr.entity/ident terminal-attr-md)})))

           [{:attr-ident terminal-attr-ident
             :coerce-as-attr-ident terminal-attr-ident
             :alias  {:parent parent-alias}
             :attribute-path/joins joins}
            path-aliases]))))))

(defn- enrich-sibling-eql-nodes
  [db-adapter parent-alias eql-nodes]
  (first
   (reduce
    (fn [[nodes path-aliases] eql-node]
      (if
       (and
        (= :prop (:type eql-node))
        (dsl/attribute-path-expression? (:key eql-node)))

        (let [[attribute-path-data updated-path-aliases]
              (enrich-attribute-path
               db-adapter
               parent-alias
               (first (:key eql-node))
               path-aliases)]

          [(conj nodes (merge eql-node attribute-path-data))
           updated-path-aliases])

        [(conj nodes (enrich-eql-node db-adapter eql-node parent-alias))
         path-aliases]))
    [[] {}]
    eql-nodes)))

(defn- resolve-wid-card-attributes [{:keys [heql-config heql-meta-data]
                                     :as   db-adapter} self-alias eql-nodes]
  (let [eql-nodes (enrich-sibling-eql-nodes db-adapter self-alias eql-nodes)]
    (if (= :eql.mode/lenient (:eql/mode heql-config))
      (let [[props joins]         ((juxt filter remove) #(= :prop (:type %)) eql-nodes)
            wild-card-select-node (some #(when (and (keyword? (:key %))
                                                    (= "*" (name (:key %)))) %) props)]
        (if wild-card-select-node
          (concat (resolve-eql-nodes heql-meta-data wild-card-select-node) joins)
          eql-nodes))
      eql-nodes)))

(defn- enrich-relationship-path [db-adapter path]
  (let [heql-meta-data (:heql-meta-data db-adapter)
        attrs-md (mapv #(heql-md/attr-meta-data heql-meta-data %) path)]
    (doseq [attr-md attrs-md]
      (when-not (and (= :attr.type/ref (:attr/type attr-md))
                     (= :attr.ref.cardinality/one (:attr.ref/cardinality attr-md)))
        (throw
         (ex-info
          (str "Relationship path can only traverse to-one relationships: " (:attr/ident attr-md))
          {:relationship-path path
           :attribute (:attr/ident attr-md)}))))

    (doseq [[left right] (partition 2 1 attrs-md)]
      (when-not (= (:attr.ref/type left) (:attr.entity/ident right))
        (throw
         (ex-info
          (str "Invalid relationship path at " (:attr/ident right))
          {:relationship-path path
           :attribute (:attr/ident right)
           :expected-entity (:attr.ref/type left)
           :actual-entity (:attr.entity/ident right)}))))

    {:attr-ident (last path)
     :relationship-path path}))

(defn-
  enrich-eql-node
  "Adds ident & alias to the eql node and also resolve wild-card-select props"
  ([db-adapter eql-node]
   (enrich-eql-node db-adapter eql-node nil))
  ([db-adapter eql-node parent-alias]
   (let [attr-ident               (eql-node->attr-ident eql-node)
         function-attribute-ident (and
                                   (= :prop (:type eql-node))
                                   (if (dsl/alias-expression? (:key eql-node))
                                     (dsl/function-expression? (first (:key eql-node)))
                                     (dsl/function-expression? (:key eql-node))))]
     (case (:type eql-node)
       :root (update (assoc eql-node :attr-ident attr-ident) :children
                     (fn [eql-nodes]
                       (vec (map #(enrich-eql-node db-adapter %) eql-nodes))))
       :join (let [self-alias (gensym)
                   eql-node (assoc eql-node
                                   :alias {:self self-alias
                                           :parent parent-alias}
                                   :attr-ident attr-ident)
                   eql-node (if (dsl/attribute-path-expression? (:key eql-node))
                              (merge eql-node
                                     (enrich-relationship-path db-adapter (first (:key eql-node))))
                              eql-node)]
               (update eql-node :children
                       (partial resolve-wid-card-attributes db-adapter self-alias)))
       :prop (if (dsl/attribute-path-expression? (:key eql-node))
               (merge eql-node
                      (enrich-attribute-path db-adapter parent-alias (first (:key eql-node))))
               (->
                (if function-attribute-ident
                  (assoc eql-node :function-args-attribute-ident (function-args-attribute-ident eql-node))
                  (assoc eql-node :coerce-as-attr-ident attr-ident))
                (assoc :attr-ident attr-ident)
                (assoc-in [:alias :parent] parent-alias)
                (assoc :function-attribute-ident function-attribute-ident)))))))

(defn query [db-adapter eql-query]
  (let [{:keys [heql-meta-data heql-config]} db-adapter
        {:attr/keys [return-as aggregate-attr-convention]} heql-config
        eql-query (case (:eql/mode heql-config)
                    :eql.mode/lenient (trace>> :transformed-eql (transform-honeyeql-queries eql-query))
                    :eql.mode/strict  eql-query)
        eql-node (trace>> :raw-eql-ast (eql/query->ast eql-query))
        enriched-eql-node (trace>> :eql-ast (enrich-eql-node db-adapter eql-node))
        result-attr->coerce-as-attr-ident (result-attr->coerce-as-attr-ident enriched-eql-node)]
    (map  #(transform-keys return-as %)
          (json/read-str (->> enriched-eql-node
                              (dsl/eql->hsql db-adapter heql-meta-data)
                              (trace>> :hsql)
                              (db/to-sql db-adapter)
                              (trace>> :sql)
                              (db/query db-adapter))
                         :bigdec true
                         :key-fn #(json-key-fn return-as aggregate-attr-convention %)
                         :value-fn #(json-value-fn db-adapter return-as result-attr->coerce-as-attr-ident %1 %2)))))

(defn query-single [db-adapter eql-query]
  (first (query db-adapter eql-query)))

(defn db-spec [db-adapter]
  (:db-spec db-adapter))

(defn use-tx [db-adapter tx]
  (assoc db-adapter :db-spec tx))