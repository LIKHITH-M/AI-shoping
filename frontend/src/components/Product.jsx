import { useNavigate, useParams } from "react-router-dom";
import { useContext, useEffect } from "react";
import { useState } from "react";
import AppContext from "../Context/Context";
import API from "../axios";
import UpdateProduct from "./UpdateProduct";
const Product = () => {
  const { id } = useParams();
  const { data, addToCart, removeFromCart, cart, refreshData } =
    useContext(AppContext);
  const [product, setProduct] = useState(null);
  const [imageUrl, setImageUrl] = useState("");
  const [recommendations, setRecommendations] = useState([]);
  const [recSource, setRecSource] = useState("");
  const navigate = useNavigate();
  const isAdmin = localStorage.getItem("role") === "ADMIN";

  useEffect(() => {
    const fetchProduct = async () => {
      try {
        const response = await API.get(
          `/product/${id}`
        );
        setProduct(response.data);
        if (localStorage.getItem("token")) {
          API.post("/events/behavior", {
            eventType: "PRODUCT_VIEWED",
            productId: Number(id),
            metadata: { category: response.data.category, brand: response.data.brand },
          }).catch(() => {});
        }
        if (response.data.imageName) {
          fetchImage();
        }
      } catch (error) {
        console.error("Error fetching product:", error);
      }
    };

    const fetchImage = async () => {
      const response = await API.get(
        `/product/${id}/image`,
        { responseType: "blob" }
      );
      setImageUrl(URL.createObjectURL(response.data));
    };

    const fetchRecommendations = async () => {
      try {
        const res = await API.get(`/product/${id}/frequently-bought-together?limit=4`);
        setRecommendations(res.data?.items || []);
        setRecSource(res.data?.source || "");
      } catch {
        setRecommendations([]);
      }
    };

    fetchProduct();
    fetchRecommendations();
  }, [id]);

  const deleteProduct = async () => {
    try {
      await API.delete(`/product/${id}`);
      removeFromCart(id);
      console.log("Product deleted successfully");
      alert("Product deleted successfully");
      refreshData();
      navigate("/");
    } catch (error) {
      console.error("Error deleting product:", error);
    }
  };

  const handleEditClick = () => {
    navigate(`/product/update/${id}`);
  };

  const handlAddToCart = () => {
    addToCart(product);
    alert("Product added to cart");
  };
  if (!product) {
    return (
      <h2 className="text-center" style={{ padding: "10rem" }}>
        Loading...
      </h2>
    );
  }
  return (
    <>
      <div className="containers" style={{ display: "flex" }}>
        <img
          className="left-column-img"
          src={imageUrl}
          alt={product.imageName}
          style={{ width: "50%", height: "auto" }}
        />

        <div className="right-column" style={{ width: "50%" }}>
          <div className="product-description">
            <div style={{display:'flex',justifyContent:'space-between' }}>
            <span style={{ fontSize: "1.2rem", fontWeight: 'lighter' }}>
              {product.category}
            </span>
            <p className="release-date" style={{ marginBottom: "2rem" }}>
              
              <h6>Listed : <span> <i> {new Date(product.releaseDate).toLocaleDateString()}</i></span></h6>
              {/* <i> {new Date(product.releaseDate).toLocaleDateString()}</i> */}
            </p>
            </div>
            
           
            <h1 style={{ fontSize: "2rem", marginBottom: "0.5rem",textTransform: 'capitalize', letterSpacing:'1px' }}>
              {product.name}
            </h1>
            <i style={{ marginBottom: "3rem" }}>{product.brand}</i>
            <p style={{fontWeight:'bold',fontSize:'1rem',margin:'10px 0px 0px'}}>PRODUCT DESCRIPTION :</p>
            <p style={{ marginBottom: "1rem" }}>{product.description}</p>
            {product.attributes && Object.keys(product.attributes).length > 0 && (
              <div className="mt-3 mb-3">
                <p style={{ fontWeight: "bold", fontSize: "0.95rem", marginBottom: "0.5rem" }}>
                  SPECIFICATIONS :
                </p>
                <table className="table table-sm table-bordered">
                  <tbody>
                    {Object.entries(product.attributes).map(([key, val]) => (
                      <tr key={key}>
                        <th style={{ width: "40%", textTransform: "capitalize" }}>{key}</th>
                        <td>{String(val)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          <div className="product-price">
            <span style={{ fontSize: "2rem", fontWeight: "bold" }}>
              {"₹" + product.price}
            </span>
            <button
              className={`cart-btn ${
                !product.available ? "disabled-btn" : ""
              }`}
              onClick={handlAddToCart}
              disabled={!product.available}
              style={{
                padding: "1rem 2rem",
                fontSize: "1rem",
                backgroundColor: "#007bff",
                color: "white",
                border: "none",
                borderRadius: "5px",
                cursor: "pointer",
                marginBottom: "1rem",
              }}
            >
              {product.available ? "Add to cart" : "Out of Stock"}
            </button>
            <h6 style={{ marginBottom: "1rem" }}>
              Stock Available :{" "}
              <i style={{ color: "green", fontWeight: "bold" }}>
                {product.stockQuantity}
              </i>
            </h6>
          
          </div>
          {isAdmin && (
            <div className="update-button" style={{ display: "flex", gap: "1rem" }}>
              <button
                className="btn btn-primary"
                type="button"
                onClick={handleEditClick}
                style={{
                  padding: "1rem 2rem",
                  fontSize: "1rem",
                  backgroundColor: "#007bff",
                  color: "white",
                  border: "none",
                  borderRadius: "5px",
                  cursor: "pointer",
                }}
              >
                Update
              </button>
              {/* <UpdateProduct product={product} onUpdate={handleUpdate} /> */}
              <button
                className="btn btn-primary"
                type="button"
                onClick={deleteProduct}
                style={{
                  padding: "1rem 2rem",
                  fontSize: "1rem",
                  backgroundColor: "#dc3545",
                  color: "white",
                  border: "none",
                  borderRadius: "5px",
                  cursor: "pointer",
                }}
              >
                Delete
              </button>
            </div>
          )}
        </div>
      </div>

      {recommendations.length > 0 && (
        <div className="container mt-4 mb-5">
          <div className="d-flex justify-content-between align-items-center mb-3">
            <h4 className="mb-0">Frequently Bought Together</h4>
            {recSource && (
              <span className="badge bg-secondary text-uppercase" style={{ fontSize: "0.7rem" }}>
                {recSource}
              </span>
            )}
          </div>
          <div className="row g-3">
            {recommendations.map((rec) => (
              <div className="col-6 col-md-3" key={rec.id}>
                <div className="card h-100 shadow-sm">
                  <div className="card-body d-flex flex-column justify-content-between">
                    <div>
                      <small className="text-muted">{rec.category}</small>
                      <h6
                        className="card-title mt-1"
                        style={{ cursor: "pointer" }}
                        onClick={() => navigate(`/product/${rec.id}`)}
                      >
                        {rec.name}
                      </h6>
                      <p className="fw-bold mb-2">{"₹" + rec.price}</p>
                    </div>
                    <div className="d-flex gap-2">
                      <button
                        className="btn btn-outline-primary btn-sm flex-grow-1"
                        onClick={() => navigate(`/product/${rec.id}`)}
                      >
                        View
                      </button>
                      <button
                        className="btn btn-primary btn-sm"
                        onClick={() => addToCart(rec)}
                        disabled={!rec.available}
                      >
                        Add
                      </button>
                    </div>
                  </div>
                </div>
              </div>
            ))}
          </div>
        </div>
      )}
    </>
  );
};

export default Product;