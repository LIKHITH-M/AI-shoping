import React, { useContext, useEffect, useState } from "react";
import { Link } from "react-router-dom";
import API from "../axios";
import AppContext from "../Context/Context";
import unplugged from "../assets/unplugged.png"

const Home = ({ selectedCategory }) => {
  const { data, isError, addToCart, refreshData } = useContext(AppContext);
  const [products, setProducts] = useState([]);
  const [isDataFetched, setIsDataFetched] = useState(false);

  useEffect(() => {
    if (!isDataFetched) {
      refreshData();
      setIsDataFetched(true);
    }
  }, [refreshData, isDataFetched]);

  useEffect(() => {
    if (data && data.length > 0) {
      const fetchImagesAndUpdateProducts = async () => {
        const updatedProducts = await Promise.all(
          data.map(async (product) => {
            try {
              const response = await API.get(
                `/product/${product.id}/image`,
                { responseType: "blob" }
              );
              const imageUrl = URL.createObjectURL(response.data);
              return { ...product, imageUrl };
            } catch (error) {
              console.error(
                "Error fetching image for product ID:",
                product.id,
                error
              );
              return { ...product, imageUrl: "placeholder-image-url" };
            }
          })
        );
        setProducts(updatedProducts);
      };

      fetchImagesAndUpdateProducts();
    }
  }, [data]);

  const filteredProducts = selectedCategory
    ? products.filter((product) => product.category === selectedCategory)
    : products;

  if (isError) {
    return (
      <h2 className="text-center" style={{ padding: "18rem" }}>
        <img src={unplugged} alt="Error" style={{ width: '100px', height: '100px' }} />
      </h2>
    );
  }
  return (
    <>
      <div className="grid">
        {filteredProducts.length === 0 ? (
          <h2
            className="text-center"
            style={{
              gridColumn: "1 / -1",
              display: "flex",
              justifyContent: "center",
              alignItems: "center",
              padding: "4rem 0",
            }}
          >
            No Products Available
          </h2>
        ) : (
          filteredProducts.map((product) => {
            const { id, brand, name, price, available, imageUrl } = product;
            return (
              <div
                className="card"
                style={{
                  boxShadow: "0 4px 10px rgba(0,0,0,0.08)",
                  backgroundColor: available ? undefined : "#ccc",
                }}
                key={id}
              >
                <Link
                  to={`/product/${id}`}
                  style={{
                    textDecoration: "none",
                    color: "inherit",
                    display: "flex",
                    flexDirection: "column",
                    flex: 1,
                    height: "100%",
                  }}
                >
                  <img
                    src={imageUrl}
                    alt={name}
                    style={{
                      width: "100%",
                      height: "170px",
                      objectFit: "cover",
                      display: "block",
                      padding: "8px",
                      borderRadius: "14px",
                    }}
                  />
                  <div
                    className="card-body"
                    style={{
                      flex: 1,
                      display: "flex",
                      flexDirection: "column",
                      justifyContent: "space-between",
                      padding: "12px 14px 16px",
                      gap: "8px",
                    }}
                  >
                    <div>
                      <h5
                        className="card-title"
                        title={name}
                        style={{
                          margin: "0 0 6px 0",
                          fontSize: "1.05rem",
                          lineHeight: "1.35",
                          minHeight: "2.7em",
                          display: "-webkit-box",
                          WebkitLineClamp: 2,
                          WebkitBoxOrient: "vertical",
                          overflow: "hidden",
                        }}
                      >
                        {name.toUpperCase()}
                      </h5>
                      <i
                        className="card-brand"
                        style={{
                          fontStyle: "italic",
                          fontSize: "0.82rem",
                          display: "block",
                        }}
                      >
                        {"~ " + brand}
                      </i>
                    </div>
                    <div style={{ marginTop: "auto" }}>
                      <hr className="hr-line" style={{ margin: "10px 0" }} />
                      <div className="home-cart-price" style={{ marginBottom: "10px" }}>
                        <h5
                          className="card-text"
                          style={{ fontWeight: "600", fontSize: "1.1rem", margin: 0 }}
                        >
                          <i className="bi bi-currency-rupee"></i>
                          {price}
                        </h5>
                      </div>
                      <button
                        className="btn-hover color-9"
                        style={{
                          margin: 0,
                          width: "100%",
                          height: "42px",
                          display: "block",
                        }}
                        onClick={(e) => {
                          e.preventDefault();
                          addToCart(product);
                        }}
                        disabled={!available}
                      >
                        {available ? "Add to Cart" : "Out of Stock"}
                      </button>
                    </div>
                  </div>
                </Link>
              </div>
            );
          })
        )}
      </div>
    </>
  );
};

export default Home;
