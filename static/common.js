// show / hide password
document.querySelectorAll(".pw .eye").forEach((btn) => {
  btn.addEventListener("click", () => {
    const input = btn.parentElement.querySelector("input");
    const show = input.type === "password";
    input.type = show ? "text" : "password";
    btn.textContent = show ? "🙈" : "👁";
    btn.setAttribute("aria-label", show ? "Hide password" : "Show password");
  });
});
// confirm before destructive forms
document.querySelectorAll("form.confirm").forEach((f) => {
  f.addEventListener("submit", (e) => { if (!confirm(f.dataset.confirm)) e.preventDefault(); });
});
// installable app (Add to Home Screen / Install app)
if ("serviceWorker" in navigator) navigator.serviceWorker.register("/sw.js").catch(() => {});
