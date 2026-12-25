// <vega-chart spec="…">: draws a Vega-Lite spec the server wrote.
//
// The drawing lives in a shadow root, so a page patching itself leaves it
// alone; it is drawn again only when the spec changes. A colour written
// `currentColor` in the spec follows the page's theme. What the element holds
// is the same chart as text: hidden here once the chart is drawn, but still
// read by screen readers, and shown when the keyboard reaches its links.
import { View, parse } from "vega";
import { compile } from "vega-lite";

const style = `
  :host { display: block }
  .text { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%) }
  .text:focus-within { position: static; width: auto; height: auto; clip-path: none }
`;

class VegaChart extends HTMLElement {
  static observedAttributes = ["spec"];

  connectedCallback() {
    this.draw();
  }

  disconnectedCallback() {
    this.view?.finalize();
    this.view = null;
  }

  attributeChangedCallback() {
    if (this.isConnected) this.draw();
  }

  async draw() {
    const spec = this.getAttribute("spec");
    if (!spec || (this.view && this.drawn === spec)) return;
    try {
      const runtime = parse(compile(JSON.parse(spec)).spec);
      const root = this.shadowRoot ?? this.attachShadow({ mode: "open" });
      root.innerHTML = `<style>${style}</style><div aria-hidden="true"></div><div class="text"><slot></slot></div>`;
      this.view?.finalize();
      this.drawn = spec;
      this.view = new View(runtime, { renderer: "svg", container: root.querySelector("div"), hover: true });
      await this.view.runAsync();
    } catch (error) {
      console.error("vega-chart", error);
      // Back to the text alone.
      if (this.shadowRoot) this.shadowRoot.innerHTML = "<slot></slot>";
    }
  }
}

customElements.define("vega-chart", VegaChart);
