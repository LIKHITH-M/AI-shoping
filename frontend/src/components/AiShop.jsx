import React, { useContext, useEffect, useRef, useState } from "react";
import { Link } from "react-router-dom";
import API from "../axios";
import AppContext from "../Context/Context";

const QUICK_PROMPTS = [
  "Find me a laptop under ₹60,000 suitable for programming",
  "Recommend headphones based on my previous purchases",
  "Find a comfortable keyboard for long coding sessions",
  "Build a complete programming desk setup under ₹10,000",
];

const AiShop = () => {
  const { addToCart, fetchCart, cart } = useContext(AppContext);

  const [messages, setMessages] = useState([]);
  const [input, setInput] = useState("");
  const [conversationId, setConversationId] = useState(null);
  const [conversations, setConversations] = useState([]);
  const [models, setModels] = useState(["openai/gpt-oss-20b", "openai/gpt-oss-120b", "qwen/qwen3.8-27b"]);
  const [selectedModel, setSelectedModel] = useState("openai/gpt-oss-20b");
  const [maxBudget, setMaxBudget] = useState("");
  const [category, setCategory] = useState("");

  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [degradedNotice, setDegradedNotice] = useState(false);
  const [personalizationEnabled, setPersonalizationEnabled] = useState(true);

  const [recommendedProducts, setRecommendedProducts] = useState([]);
  const [productImages, setProductImages] = useState({});
  const [selectedCompareIds, setSelectedCompareIds] = useState([]);
  const [comparison, setComparison] = useState(null);
  const [bundlePlan, setBundlePlan] = useState(null);
  const [pendingCartActions, setPendingCartActions] = useState([]);

  // Voice recording state
  const [isRecording, setIsRecording] = useState(false);
  const [isTranscribing, setIsTranscribing] = useState(false);
  const [voiceDraft, setVoiceDraft] = useState("");
  const [voiceError, setVoiceError] = useState("");
  const mediaRecorderRef = useRef(null);
  const audioChunksRef = useRef([]);
  const cancelledRef = useRef(false);

  useEffect(() => {
    API.get("/ai/models")
      .then((res) => {
        if (res.data?.allowedModels?.length) {
          setModels(res.data.allowedModels);
          setSelectedModel(res.data.defaultModel || res.data.allowedModels[0]);
        }
      })
      .catch(() => {});

    loadConversations();
    API.get("/privacy/personalization")
      .then((res) => setPersonalizationEnabled(Boolean(res.data?.personalizationEnabled)))
      .catch(() => {});
  }, []);

  const togglePersonalization = async (nextVal) => {
    try {
      const res = await API.put("/privacy/personalization", { personalizationEnabled: nextVal });
      setPersonalizationEnabled(Boolean(res.data?.personalizationEnabled));
    } catch {
      setError("Failed updating personalization preference.");
    }
  };

  const loadConversations = async () => {
    try {
      const res = await API.get("/ai/conversations");
      setConversations(res.data || []);
    } catch {
      // Non-fatal
    }
  };

  useEffect(() => {
    if (!recommendedProducts.length) return;
    recommendedProducts.forEach(async (p) => {
      if (productImages[p.id]) return;
      try {
        const res = await API.get(`/product/${p.id}/image`, { responseType: "blob" });
        const url = URL.createObjectURL(res.data);
        setProductImages((prev) => ({ ...prev, [p.id]: url }));
      } catch {
        // Placeholder handled on render
      }
    });
  }, [recommendedProducts]);

  const sendMessage = async (textOverride) => {
    const query = (textOverride ?? input).trim();
    if (!query || loading) return;

    setError("");
    setLoading(true);
    setMessages((prev) => [...prev, { role: "user", content: query }]);
    if (!textOverride) setInput("");
    setVoiceDraft("");

    try {
      const res = await API.post("/ai/chat", {
        conversationId,
        message: query,
        model: selectedModel,
        maxBudget: maxBudget ? Number(maxBudget) : null,
        category: category || null,
      });

      const data = res.data;
      setConversationId(data.conversationId);
      setDegradedNotice(Boolean(data.degradedFallback));
      setMessages((prev) => [
        ...prev,
        { role: "assistant", content: data.assistantMessage, modelUsed: data.modelUsed },
      ]);

      if (data.recommendedProducts?.length) {
        setRecommendedProducts(data.recommendedProducts);
        API.post("/events/behavior", {
          eventType: "AI_RECOMMENDATION_SHOWN",
          metadata: {
            count: data.recommendedProducts.length,
            productIds: data.recommendedProducts.map((p) => p.id),
          },
        }).catch(() => {});
      }
      if (data.comparison) setComparison(data.comparison);
      if (data.bundlePlan) setBundlePlan(data.bundlePlan);
      if (data.pendingCartActions?.length) {
        setPendingCartActions(data.pendingCartActions);
      }
      loadConversations();
    } catch (err) {
      const msg = err.response?.data?.message || "AI assistant request failed. Traditional shopping remains available.";
      setError(msg);
    } finally {
      setLoading(false);
    }
  };

  const handleConfirmCartAction = async (action, idx) => {
    try {
      await API.post("/ai/cart/confirm", {
        productId: action.productId,
        quantity: action.quantity,
      });
      await fetchCart();
      setPendingCartActions((prev) => prev.filter((_, i) => i !== idx));
      API.post("/events/behavior", {
        eventType: "AI_RECOMMENDATION_ACCEPTED",
        productId: action.productId,
      }).catch(() => {});
    } catch (err) {
      setError(err.response?.data?.message || "Could not add item to cart.");
    }
  };

  const handleToggleCompare = (id) => {
    setSelectedCompareIds((prev) =>
      prev.includes(id) ? prev.filter((x) => x !== id) : prev.length < 4 ? [...prev, id] : prev
    );
  };

  const handleCompareSelected = async () => {
    if (selectedCompareIds.length < 2) return;
    try {
      const res = await API.post("/ai/compare", selectedCompareIds);
      setComparison(res.data);
    } catch (err) {
      setError(err.response?.data?.message || "Comparison failed");
    }
  };

  const handleSelectConversation = async (convId) => {
    try {
      const res = await API.get(`/ai/conversations/${convId}`);
      setConversationId(res.data.conversationId);
      setMessages(res.data.messages || []);
    } catch {
      setError("Failed to load conversation.");
    }
  };

  const startNewChat = () => {
    setConversationId(null);
    setMessages([]);
    setComparison(null);
    setBundlePlan(null);
    setPendingCartActions([]);
  };

  // Voice recording using browser MediaRecorder API
  const startRecording = async () => {
    setVoiceError("");
    setVoiceDraft("");
    cancelledRef.current = false;

    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      setVoiceError("Browser microphone API is unavailable.");
      return;
    }

    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      const recorder = new MediaRecorder(stream);
      audioChunksRef.current = [];

      recorder.ondataavailable = (e) => {
        if (e.data && e.data.size > 0) {
          audioChunksRef.current.push(e.data);
        }
      };

      recorder.onstop = async () => {
        stream.getTracks().forEach((t) => t.stop());
        if (cancelledRef.current) return;

        const blob = new Blob(audioChunksRef.current, { type: recorder.mimeType || "audio/webm" });
        if (blob.size === 0) {
          setVoiceError("No audio was captured.");
          return;
        }
        setIsTranscribing(true);
        try {
          const formData = new FormData();
          formData.append("audio", blob, "voice-query.webm");
          const res = await API.post("/ai/voice/transcribe", formData, {
            headers: { "Content-Type": "multipart/form-data" },
          });
          setVoiceDraft(res.data?.text || "");
        } catch (err) {
          setVoiceError(err.response?.data?.message || "Speech transcription failed. Please type your query.");
        } finally {
          setIsTranscribing(false);
        }
      };

      mediaRecorderRef.current = recorder;
      recorder.start();
      setIsRecording(true);
    } catch (err) {
      setVoiceError("Microphone permission denied or unavailable.");
    }
  };

  const stopRecording = () => {
    if (mediaRecorderRef.current && isRecording) {
      mediaRecorderRef.current.stop();
      setIsRecording(false);
    }
  };

  const cancelRecording = () => {
    cancelledRef.current = true;
    if (mediaRecorderRef.current && isRecording) {
      mediaRecorderRef.current.stop();
      setIsRecording(false);
    }
    setVoiceDraft("");
  };

  return (
    <div className="container-fluid" style={{ marginTop: "75px", paddingBottom: "40px" }}>
      <div className="row g-3">
        {/* Left Sidebar: Sessions & Controls */}
        <div className="col-lg-3">
          <div className="card shadow-sm p-3 mb-3">
            <div className="d-flex justify-content-between align-items-center mb-2">
              <h5 className="mb-0">
                <i className="bi bi-stars text-primary me-2"></i>AI Shopping
              </h5>
              <Link to="/" className="btn btn-outline-secondary btn-sm">
                Traditional Mode
              </Link>
            </div>
            <small className="text-muted mb-3 d-block">
              Shared Cart: <strong>{cart?.length || 0}</strong> item(s)
            </small>

            <label className="form-label small fw-semibold">Model (Groq Free Tier)</label>
            <select
              className="form-select form-select-sm mb-2"
              value={selectedModel}
              onChange={(e) => setSelectedModel(e.target.value)}
            >
              {models.map((m) => (
                <option key={m} value={m}>{m}</option>
              ))}
            </select>

            <div className="row g-2 mb-3">
              <div className="col-6">
                <label className="form-label small fw-semibold">Max Budget (₹)</label>
                <input
                  type="number"
                  className="form-control form-control-sm"
                  placeholder="e.g. 60000"
                  value={maxBudget}
                  onChange={(e) => setMaxBudget(e.target.value)}
                />
              </div>
              <div className="col-6">
                <label className="form-label small fw-semibold">Category</label>
                <input
                  type="text"
                  className="form-control form-control-sm"
                  placeholder="e.g. Laptop"
                  value={category}
                  onChange={(e) => setCategory(e.target.value)}
                />
              </div>
            </div>

            <button className="btn btn-primary btn-sm w-100 mb-2" onClick={startNewChat}>
              <i className="bi bi-plus-circle me-1"></i>New Conversation
            </button>

            <div className="form-check form-switch mb-3">
              <input
                className="form-check-input"
                type="checkbox"
                id="personalizationSwitch"
                checked={personalizationEnabled}
                onChange={(e) => togglePersonalization(e.target.checked)}
              />
              <label className="form-check-label small" htmlFor="personalizationSwitch">
                Personalized Ranking
              </label>
            </div>

            <h6 className="small text-uppercase text-muted">Recent Sessions</h6>
            <div className="list-group list-group-flush" style={{ maxHeight: "220px", overflowY: "auto" }}>
              {conversations.length === 0 && (
                <small className="text-muted">No saved conversations yet.</small>
              )}
              {conversations.map((c) => (
                <button
                  key={c.conversationId}
                  type="button"
                  className={`list-group-item list-group-item-action py-2 small ${
                    c.conversationId === conversationId ? "active" : ""
                  }`}
                  onClick={() => handleSelectConversation(c.conversationId)}
                >
                  {c.title || "AI Session"}
                </button>
              ))}
            </div>
          </div>
        </div>

        {/* Center/Right: Chat, Voice, Verified Product Cards, Compare & Bundle */}
        <div className="col-lg-9">
          {degradedNotice && (
            <div className="alert alert-warning py-2">
              LLM provider is currently unavailable — showing verified deterministic catalog search results.
            </div>
          )}
          {error && <div className="alert alert-danger py-2">{error}</div>}
          {voiceError && <div className="alert alert-warning py-2">{voiceError}</div>}

          {/* Quick Prompts */}
          <div className="d-flex flex-wrap gap-2 mb-3">
            {QUICK_PROMPTS.map((q) => (
              <button
                key={q}
                type="button"
                className="btn btn-outline-primary btn-sm"
                onClick={() => sendMessage(q)}
              >
                {q}
              </button>
            ))}
          </div>

          {/* Chat History Card */}
          <div className="card shadow-sm mb-3">
            <div className="card-body" style={{ maxHeight: "340px", overflowY: "auto" }}>
              {messages.length === 0 ? (
                <p className="text-muted mb-0">
                  Ask in natural language or use your microphone to search, compare products, or build a budget-constrained setup.
                </p>
              ) : (
                messages.map((m, idx) => (
                  <div
                    key={idx}
                    className={`mb-2 d-flex ${m.role === "user" ? "justify-content-end" : "justify-content-start"}`}
                  >
                    <div
                      className={`p-2 px-3 rounded-3 ${
                        m.role === "user" ? "bg-primary text-white" : "bg-body-tertiary border"
                      }`}
                      style={{ maxWidth: "82%", whiteSpace: "pre-wrap" }}
                    >
                      <div>{m.content}</div>
                      {m.modelUsed && (
                        <small className="text-muted d-block mt-1" style={{ fontSize: "0.7rem" }}>
                          Model: {m.modelUsed}
                        </small>
                      )}
                    </div>
                  </div>
                ))
              )}
              {loading && <div className="text-muted small">Thinking & verifying live catalog...</div>}
            </div>

            {/* Pending Cart Confirmations */}
            {pendingCartActions.length > 0 && (
              <div className="px-3 pb-2">
                {pendingCartActions.map((act, idx) => (
                  <div
                    key={`${act.productId}-${idx}`}
                    className="alert alert-info d-flex justify-content-between align-items-center py-2 mb-2"
                  >
                    <span>
                      Confirm adding <strong>{act.quantity}x {act.productName}</strong> (₹{act.unitPrice}) to cart?
                    </span>
                    <div className="d-flex gap-2">
                      <button
                        className="btn btn-success btn-sm"
                        onClick={() => handleConfirmCartAction(act, idx)}
                      >
                        Confirm Add to Cart
                      </button>
                      <button
                        className="btn btn-outline-secondary btn-sm"
                        onClick={() => setPendingCartActions((prev) => prev.filter((_, i) => i !== idx))}
                      >
                        Dismiss
                      </button>
                    </div>
                  </div>
                ))}
              </div>
            )}

            {/* Voice Review Box */}
            {(isTranscribing || voiceDraft) && (
              <div className="px-3 pb-2">
                <div className="border rounded p-2 bg-body-tertiary">
                  <label className="form-label small fw-semibold mb-1">
                    {isTranscribing ? "Transcribing voice with Groq Whisper..." : "Review / Edit Voice Transcription:"}
                  </label>
                  {!isTranscribing && (
                    <div className="input-group input-group-sm">
                      <input
                        type="text"
                        className="form-control"
                        value={voiceDraft}
                        onChange={(e) => setVoiceDraft(e.target.value)}
                      />
                      <button className="btn btn-primary" onClick={() => sendMessage(voiceDraft)}>
                        Submit Query
                      </button>
                      <button className="btn btn-outline-secondary" onClick={() => setVoiceDraft("")}>
                        Clear
                      </button>
                    </div>
                  )}
                </div>
              </div>
            )}

            {/* Input & Voice Controls */}
            <div className="card-footer bg-body-tertiary">
              <form
                className="d-flex gap-2"
                onSubmit={(e) => {
                  e.preventDefault();
                  sendMessage();
                }}
              >
                <input
                  type="text"
                  className="form-control"
                  placeholder="Describe what you need (budget, specs, use case)..."
                  value={input}
                  onChange={(e) => setInput(e.target.value)}
                />
                {!isRecording ? (
                  <button
                    type="button"
                    className="btn btn-outline-secondary"
                    onClick={startRecording}
                    title="Voice Shopping"
                    aria-label="Voice Shopping"
                  >
                    <i className="bi bi-mic-fill"></i>
                  </button>
                ) : (
                  <>
                    <button type="button" className="btn btn-danger" onClick={stopRecording}>
                      <i className="bi bi-stop-fill"></i> Stop
                    </button>
                    <button type="button" className="btn btn-outline-secondary" onClick={cancelRecording}>
                      Cancel
                    </button>
                  </>
                )}
                <button type="submit" className="btn btn-primary" disabled={loading}>
                  Send
                </button>
              </form>
            </div>
          </div>

          {/* Deterministic Budget Bundle Breakdown */}
          {bundlePlan && (
            <div className="card shadow-sm mb-3 border-success">
              <div className="card-header bg-success text-white d-flex justify-content-between">
                <span>Budget Optimization Plan</span>
                <strong>
                  Total: ₹{bundlePlan.totalCost} / ₹{bundlePlan.maxBudget} (Remaining: ₹{bundlePlan.remainingBudget})
                </strong>
              </div>
              <div className="card-body">
                <p className="mb-2">{bundlePlan.explanation}</p>
                {bundlePlan.selectedItems?.length > 0 && (
                  <ul className="list-group list-group-flush">
                    {bundlePlan.selectedItems.map((bi, idx) => (
                      <li key={idx} className="list-group-item d-flex justify-content-between">
                        <span>
                          <strong>{bi.product.name}</strong> ({bi.categorySlot || bi.product.category})
                        </span>
                        <span>₹{bi.lineTotal}</span>
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            </div>
          )}

          {/* Verified Product Cards */}
          {recommendedProducts.length > 0 && (
            <div className="mb-3">
              <div className="d-flex justify-content-between align-items-center mb-2">
                <h5 className="mb-0">Verified Catalog Matches</h5>
                {selectedCompareIds.length >= 2 && (
                  <button className="btn btn-outline-primary btn-sm" onClick={handleCompareSelected}>
                    Compare Selected ({selectedCompareIds.length})
                  </button>
                )}
              </div>
              <div className="row g-3">
                {recommendedProducts.map((p) => (
                  <div className="col-md-4" key={p.id}>
                    <div className="card h-100 shadow-sm">
                      <img
                        src={productImages[p.id] || "https://via.placeholder.com/250x140?text=Product"}
                        alt={p.name}
                        className="card-img-top"
                        style={{ height: "140px", objectFit: "cover" }}
                      />
                      <div className="card-body d-flex flex-column justify-content-between">
                        <div>
                          <div className="d-flex justify-content-between align-items-start">
                            <h6 className="card-title mb-1">{p.name}</h6>
                            <span className={`badge ${p.available ? "bg-success" : "bg-danger"}`}>
                              {p.available ? `Stock: ${p.stockQuantity}` : "Out of Stock"}
                            </span>
                          </div>
                          <small className="text-muted d-block mb-2">
                            {p.brand} · {p.category}
                          </small>
                          <div className="fw-bold fs-5 mb-2">₹{p.price}</div>
                          {p.attributes && Object.keys(p.attributes).length > 0 && (
                            <div className="small text-muted mb-2">
                              {Object.entries(p.attributes)
                                .slice(0, 4)
                                .map(([k, v]) => `${k}: ${v}`)
                                .join(" | ")}
                            </div>
                          )}
                        </div>
                        <div className="d-flex flex-column gap-1">
                          <div className="d-flex gap-2">
                            <button
                              className="btn btn-primary btn-sm flex-grow-1"
                              disabled={!p.available}
                              onClick={() => addToCart(p)}
                            >
                              Add to Cart
                            </button>
                            <Link
                              to={`/product/${p.id}`}
                              className="btn btn-outline-secondary btn-sm"
                              onClick={() => {
                                API.post("/events/behavior", {
                                  eventType: "AI_RECOMMENDATION_CLICKED",
                                  productId: p.id,
                                }).catch(() => {});
                              }}
                            >
                              Details
                            </Link>
                          </div>
                          <label className="form-check small mt-1">
                            <input
                              type="checkbox"
                              className="form-check-input"
                              checked={selectedCompareIds.includes(p.id)}
                              onChange={() => handleToggleCompare(p.id)}
                            />
                            <span className="form-check-label">Compare</span>
                          </label>
                        </div>
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* Comparison Matrix */}
          {comparison && comparison.products?.length >= 2 && (
            <div className="card shadow-sm mb-3">
              <div className="card-header fw-bold">Side-by-Side Product Comparison</div>
              <div className="table-responsive">
                <table className="table table-bordered table-sm mb-0">
                  <thead>
                    <tr>
                      <th>Attribute</th>
                      {comparison.products.map((p) => (
                        <th key={p.id}>{p.name}</th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    <tr>
                      <th>Brand</th>
                      {comparison.products.map((p) => (
                        <td key={p.id}>{p.brand}</td>
                      ))}
                    </tr>
                    <tr>
                      <th>Price</th>
                      {comparison.products.map((p) => (
                        <td key={p.id} className="fw-bold">₹{p.price}</td>
                      ))}
                    </tr>
                    <tr>
                      <th>Availability</th>
                      {comparison.products.map((p) => (
                        <td key={p.id}>{p.available ? `In stock (${p.stockQuantity})` : "Out of stock"}</td>
                      ))}
                    </tr>
                    {(comparison.attributeKeys || []).map((key) => (
                      <tr key={key}>
                        <th style={{ textTransform: "capitalize" }}>{key}</th>
                        {comparison.products.map((p) => (
                          <td key={p.id}>{p.attributes?.[key] ?? "—"}</td>
                        ))}
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </div>
      </div>
    </div>
  );
};

export default AiShop;
