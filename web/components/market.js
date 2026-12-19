export const products = {
  ar: "AR purchase",
  ap: "AP financing",
  refinance: "Refinancing",
};
export const terms = {
  ar: "The supplier offers an open invoice for purchase. Quote the net cash the supplier would receive.",
  ap: "The buyer requests early payment for its supplier. The funder purchases the supplier’s receivable at a discount, subject to supplier consent.",
  refinance: "The funder covers the outstanding bill. Quote the total the buyer would repay and the extended repayment date.",
};
export const money = (amount, currency) => new Intl.NumberFormat(currency === "INR" ? "en-IN" : "en-US", {
  style: "currency", currency, minimumFractionDigits: 2, maximumFractionDigits: 2,
}).format(amount / 100);
