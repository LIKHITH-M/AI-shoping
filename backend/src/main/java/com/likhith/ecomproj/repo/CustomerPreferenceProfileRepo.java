package com.likhith.ecomproj.repo;

import com.likhith.ecomproj.model.CustomerPreferenceProfile;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CustomerPreferenceProfileRepo extends JpaRepository<CustomerPreferenceProfile, String> {
}
