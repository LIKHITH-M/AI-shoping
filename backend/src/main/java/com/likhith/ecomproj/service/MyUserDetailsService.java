package com.likhith.ecomproj.service;

import com.likhith.ecomproj.model.User;
import com.likhith.ecomproj.repo.UserRepo;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Collections;

@Service
@Slf4j
public class MyUserDetailsService implements UserDetailsService {

    @Autowired
    private UserRepo userRepo;

    @Autowired(required = false)
    private CacheManager cacheManager;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CachedUserAuth {
        private String username;
        private String password;
        private String role;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        CachedUserAuth auth = readFromCache(username);
        if (auth == null) {
            User user = userRepo.findByUsername(username);
            if (user == null) {
                throw new UsernameNotFoundException("User not found: " + username);
            }
            auth = new CachedUserAuth(user.getUsername(), user.getPassword(), user.getRole());
            writeToCache(username, auth);
        }
        return new org.springframework.security.core.userdetails.User(
                auth.getUsername(),
                auth.getPassword(),
                Collections.singletonList(new SimpleGrantedAuthority("ROLE_" + auth.getRole())));
    }

    private CachedUserAuth readFromCache(String username) {
        if (cacheManager == null || username == null) {
            return null;
        }
        try {
            Cache cache = cacheManager.getCache("user_auth");
            return cache != null ? cache.get(username, CachedUserAuth.class) : null;
        } catch (Exception e) {
            log.debug("user_auth cache read fallback for {}: {}", username, e.getMessage());
            return null;
        }
    }

    private void writeToCache(String username, CachedUserAuth auth) {
        if (cacheManager == null || username == null || auth == null) {
            return;
        }
        try {
            Cache cache = cacheManager.getCache("user_auth");
            if (cache != null) {
                cache.put(username, auth);
            }
        } catch (Exception e) {
            log.debug("user_auth cache write skipped for {}: {}", username, e.getMessage());
        }
    }
}
