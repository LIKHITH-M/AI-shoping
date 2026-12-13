import React, { useState } from "react";

const CATEGORY_PRESETS = {
  laptop: ["Processor", "RAM", "Storage", "GPU", "Battery Capacity", "Display Size"],
  laptops: ["Processor", "RAM", "Storage", "GPU", "Battery Capacity", "Display Size"],
  clothing: ["Size", "Colour", "Material", "Fit"],
  fashion: ["Size", "Colour", "Material", "Fit"],
  headphone: ["Driver Size", "Connectivity", "Noise Cancellation", "Battery Life"],
  headphones: ["Driver Size", "Connectivity", "Noise Cancellation", "Battery Life"],
  mobile: ["Processor", "RAM", "Storage", "Display Size", "Battery Capacity", "Camera"],
  electronics: ["Model", "Connectivity", "Warranty", "Color"],
  keyboards: ["Switch Type", "Layout", "Connectivity", "Backlight"],
};

const CategoryAttributesEditor = ({ category, attributes = {}, onChange }) => {
  const [customKey, setCustomKey] = useState("");
  const [customValue, setCustomValue] = useState("");

  const normalizedCat = (category || "").trim().toLowerCase();
  const presetKeys = CATEGORY_PRESETS[normalizedCat] || [];

  const allKeys = Array.from(
    new Set([...presetKeys, ...Object.keys(attributes || {})])
  );

  const handleAttrChange = (key, value) => {
    const next = { ...(attributes || {}) };
    if (value === "") {
      delete next[key];
    } else {
      next[key] = value;
    }
    onChange(next);
  };

  const handleAddCustom = () => {
    const key = customKey.trim();
    if (!key) return;
    const next = { ...(attributes || {}), [key]: customValue.trim() };
    onChange(next);
    setCustomKey("");
    setCustomValue("");
  };

  const handleRemove = (key) => {
    const next = { ...(attributes || {}) };
    delete next[key];
    onChange(next);
  };

  return (
    <div className="col-12 mt-2">
      <div className="card p-3 bg-light border">
        <div className="d-flex justify-content-between align-items-center mb-2">
          <h6 className="mb-0">Category-Specific Specifications (Stored in MongoDB)</h6>
          <small className="text-muted">
            {presetKeys.length > 0
              ? `Suggested fields for ${category}`
              : "Add custom attributes for this category"}
          </small>
        </div>

        <div className="row g-2">
          {allKeys.map((key) => {
            const isPreset = presetKeys.includes(key);
            return (
              <div className="col-md-4" key={key}>
                <label className="form-label small fw-semibold mb-1">{key}</label>
                <div className="input-group input-group-sm">
                  <input
                    type="text"
                    className="form-control"
                    placeholder={`Enter ${key}`}
                    value={attributes?.[key] ?? ""}
                    onChange={(e) => handleAttrChange(key, e.target.value)}
                  />
                  {!isPreset && (
                    <button
                      type="button"
                      className="btn btn-outline-danger"
                      onClick={() => handleRemove(key)}
                      title="Remove attribute"
                    >
                      ×
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>

        <div className="row g-2 mt-2 align-items-end">
          <div className="col-md-4">
            <input
              type="text"
              className="form-control form-control-sm"
              placeholder="Custom attribute name (e.g. Weight)"
              value={customKey}
              onChange={(e) => setCustomKey(e.target.value)}
            />
          </div>
          <div className="col-md-5">
            <input
              type="text"
              className="form-control form-control-sm"
              placeholder="Attribute value (e.g. 1.4 kg)"
              value={customValue}
              onChange={(e) => setCustomValue(e.target.value)}
            />
          </div>
          <div className="col-md-3">
            <button
              type="button"
              className="btn btn-outline-primary btn-sm w-100"
              onClick={handleAddCustom}
            >
              + Add Attribute
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};

export default CategoryAttributesEditor;
