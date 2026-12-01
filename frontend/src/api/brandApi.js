import api from './axios';

export const getAllBrands = () => api.get('/brands/public/all');
export const getBrandsAdmin = (params) => api.get('/brands', { params });
export const createBrand = (data) => api.post('/brands', data);
export const updateBrand = (id, data) => api.put(`/brands/${id}`, data);
export const deleteBrand = (id) => api.delete(`/brands/${id}`);
export const deactivateBrand = (id) => api.delete(`/brands/${id}`);
export const activateBrand = (id) => api.put(`/brands/${id}/activate`);
// toggleBrand: smart – deactivates if currently active, activates otherwise
export const toggleBrand = (id, currentlyActive) =>
  currentlyActive ? api.delete(`/brands/${id}`) : api.put(`/brands/${id}/activate`);

