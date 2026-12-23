(ns ataru.maksut.maksut-util-spec
  (:require [ataru.maksut.maksut-util :as maksut-util]
            [speclj.core :refer [describe it should should= tags]]))

(describe "lasku-totals"
          (tags :unit :maksut-util)

          (it "should return amount as a number when there is no vat"
              (should= {:amount 161.00M :vat nil}
                       (maksut-util/lasku-totals {:amount "161.00"})))

          (it "should add vat to amount"
              (let [{:keys [amount vat]} (maksut-util/lasku-totals {:amount "100.00" :vat "25.5"})]
                (should (== 125.5M amount))
                (should= 25.5M vat)))

          (it "should not change amount when vat is zero"
              (should (== 161M (:amount (maksut-util/lasku-totals {:amount "161.00" :vat "0"}))))))
