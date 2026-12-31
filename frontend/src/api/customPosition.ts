import { request } from './request';
import type { CategoryDTO } from './skill';

export interface CustomPositionDTO {
  id: number;
  name: string;
  jdText: string;
  categories: CategoryDTO[];
  createdAt: string;
}

export interface CreateCustomPositionRequest {
  name: string;
  jdText: string;
  categories: CategoryDTO[];
}

export const customPositionApi = {
  async list(): Promise<CustomPositionDTO[]> {
    return request.get<CustomPositionDTO[]>('/api/interview/custom-positions');
  },

  async create(req: CreateCustomPositionRequest): Promise<CustomPositionDTO> {
    return request.post<CustomPositionDTO>('/api/interview/custom-positions', req);
  },

  async remove(id: number): Promise<void> {
    return request.delete<void>(`/api/interview/custom-positions/${id}`);
  },
};
